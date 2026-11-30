package translate

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"strings"
	"time"

	"golang.org/x/sync/singleflight"
)

var (
	ErrTranslatorDisabled = errors.New("server translator is not configured (set LLM_API_KEY and LLM_TEXT_MODEL)")
	ErrNeedsOCRFallback   = errors.New("vision translation refused or unavailable; use OCR text mode")
)

type Config struct {
	BaseURL     string
	APIKey      string
	TextModel   string
	VisionModel string
	Timeout     time.Duration
}

type Status struct {
	Enabled      bool   `json:"enabled"`
	BaseURL      string `json:"base_url,omitempty"`
	TextModel    string `json:"text_model,omitempty"`
	VisionModel  string `json:"vision_model,omitempty"`
	CachedPages  int    `json:"cached_pages"`
}

type Service struct {
	cfg        Config
	store      *Store
	httpClient *http.Client
	group      singleflight.Group
}

func NewService(cfg Config, store *Store) *Service {
	timeout := cfg.Timeout
	if timeout <= 0 {
		timeout = 90 * time.Second
	}
	return &Service{
		cfg:   cfg,
		store: store,
		httpClient: &http.Client{
			Timeout: timeout,
		},
	}
}

func (s *Service) IsEnabled() bool {
	return s.cfg.BaseURL != "" && s.cfg.APIKey != "" && s.cfg.TextModel != ""
}

func (s *Service) Status(ctx context.Context) Status {
	count, _ := s.store.Count(ctx)
	return Status{
		Enabled:     s.IsEnabled(),
		BaseURL:     s.cfg.BaseURL,
		TextModel:   s.cfg.TextModel,
		VisionModel: s.cfg.VisionModel,
		CachedPages: count,
	}
}

func (s *Service) GetCached(ctx context.Context, pageHash, targetLang string) (*PageTranslation, bool, error) {
	return s.store.Get(ctx, pageHash, targetLang)
}

func (s *Service) DeleteCached(ctx context.Context, pageHash, targetLang string) error {
	return s.store.Delete(ctx, pageHash, targetLang)
}

func (s *Service) SaveManualPage(ctx context.Context, tr PageTranslation) (*PageTranslation, error) {
	hash := strings.ToLower(strings.TrimSpace(tr.PageHash))
	if hash == "" {
		return nil, fmt.Errorf("page_hash is required")
	}
	targetLang := normalizeLang(tr.TargetLang)
	sourceLang := strings.TrimSpace(tr.SourceLang)
	if sourceLang == "" {
		sourceLang = "auto"
	}
	saved := PageTranslation{
		PageHash:   hash,
		TargetLang: targetLang,
		SourceLang: sourceLang,
		Engine:     "manual_edit",
		Blocks:     tr.Blocks,
		UpdatedAt:  time.Now().Unix(),
	}
	if saved.Blocks == nil {
		saved.Blocks = []Block{}
	}
	if err := s.store.Put(ctx, saved); err != nil {
		return nil, err
	}
	return &saved, nil
}

func (s *Service) MarkChapterTranslated(ctx context.Context, rec ChapterRecord) error {
	rec.TargetLang = normalizeLang(rec.TargetLang)
	return s.store.PutChapterRecord(ctx, rec)
}

func (s *Service) ChapterManifest(ctx context.Context) (TranslatedChaptersManifest, error) {
	return s.store.ChapterManifest(ctx)
}

type TranslateBlocksRequest struct {
	PageHash   string  `json:"page_hash"`
	TargetLang string  `json:"target_lang"`
	SourceLang string  `json:"source_lang"`
	Force      bool    `json:"force"`
	Blocks     []Block `json:"blocks"`
}

func (s *Service) TranslateBlocks(ctx context.Context, req TranslateBlocksRequest) (*PageTranslation, error) {
	targetLang := normalizeLang(req.TargetLang)
	sourceLang := strings.TrimSpace(req.SourceLang)
	if sourceLang == "" {
		sourceLang = "auto"
	}

	if !req.Force {
		if cached, ok, err := s.store.Get(ctx, req.PageHash, targetLang); err == nil && ok {
			return cached, nil
		}
	}

	// Empty page (no speech bubbles detected): cache empty result so we don't re-OCR it every time.
	if len(req.Blocks) == 0 {
		tr := PageTranslation{
			PageHash:   strings.ToLower(req.PageHash),
			TargetLang: targetLang,
			SourceLang: sourceLang,
			Engine:     "empty",
			Blocks:     []Block{},
			UpdatedAt:  time.Now().Unix(),
		}
		_ = s.store.Put(ctx, tr)
		return &tr, nil
	}

	if !s.IsEnabled() {
		return nil, ErrTranslatorDisabled
	}

	sfKey := fmt.Sprintf("blocks:%s:%s:%v", strings.ToLower(req.PageHash), targetLang, req.Force)
	val, err, _ := s.group.Do(sfKey, func() (any, error) {
		if !req.Force {
			if cached, ok, err := s.store.Get(ctx, req.PageHash, targetLang); err == nil && ok {
				return cached, nil
			}
		}

		translated, err := s.callTextLLM(ctx, sourceLang, targetLang, req.Blocks)
		if err != nil {
			return nil, err
		}

		tr := PageTranslation{
			PageHash:   strings.ToLower(req.PageHash),
			TargetLang: targetLang,
			SourceLang: sourceLang,
			Engine:     "ocr+9router:" + s.cfg.TextModel,
			Blocks:     translated,
			UpdatedAt:  time.Now().Unix(),
		}
		if err := s.store.Put(ctx, tr); err != nil {
			return nil, fmt.Errorf("persist translation: %w", err)
		}
		return &tr, nil
	})
	if err != nil {
		return nil, err
	}
	return val.(*PageTranslation), nil
}

type TranslateVisionRequest struct {
	PageHash    string `json:"page_hash"`
	TargetLang  string `json:"target_lang"`
	SourceLang  string `json:"source_lang"`
	Force       bool   `json:"force"`
	ImageBase64 string `json:"image_base64"`
	MimeType    string `json:"mime_type"`
}

func (s *Service) TranslateVision(ctx context.Context, req TranslateVisionRequest) (*PageTranslation, error) {
	targetLang := normalizeLang(req.TargetLang)
	sourceLang := strings.TrimSpace(req.SourceLang)
	if sourceLang == "" {
		sourceLang = "auto"
	}

	if !req.Force {
		if cached, ok, err := s.store.Get(ctx, req.PageHash, targetLang); err == nil && ok {
			return cached, nil
		}
	}

	if s.cfg.BaseURL == "" || s.cfg.APIKey == "" || s.cfg.VisionModel == "" {
		return nil, ErrNeedsOCRFallback
	}
	if req.ImageBase64 == "" {
		return nil, fmt.Errorf("image_base64 is required")
	}
	mimeType := strings.TrimSpace(req.MimeType)
	if mimeType == "" {
		mimeType = "image/jpeg"
	}

	sfKey := fmt.Sprintf("vision:%s:%s:%v", strings.ToLower(req.PageHash), targetLang, req.Force)
	val, err, _ := s.group.Do(sfKey, func() (any, error) {
		blocks, err := s.callVisionLLM(ctx, sourceLang, targetLang, req.ImageBase64, mimeType)
		if err != nil {
			return nil, err
		}
		tr := PageTranslation{
			PageHash:   strings.ToLower(req.PageHash),
			TargetLang: targetLang,
			SourceLang: sourceLang,
			Engine:     "vision+9router:" + s.cfg.VisionModel,
			Blocks:     blocks,
			UpdatedAt:  time.Now().Unix(),
		}
		if err := s.store.Put(ctx, tr); err != nil {
			return nil, fmt.Errorf("persist vision translation: %w", err)
		}
		return &tr, nil
	})
	if err != nil {
		return nil, err
	}
	return val.(*PageTranslation), nil
}

func (s *Service) callTextLLM(ctx context.Context, sourceLang, targetLang string, blocks []Block) ([]Block, error) {
	type inputItem struct {
		I int    `json:"i"`
		T string `json:"t"`
	}
	items := make([]inputItem, len(blocks))
	for i, b := range blocks {
		items[i] = inputItem{I: i, T: b.Original}
	}
	itemsJSON, _ := json.Marshal(items)

	targetLabel := languageDisplayName(targetLang)
	sysPrompt := fmt.Sprintf(
		"You are an expert manga and comic dialogue translator. Translate every comic speech bubble into natural, idiomatic %s matching the tone and pacing of manga dialogue. "+
			"Keep sound effects concise. Preserve character tone without censorship or commentary. "+
			"Return ONLY valid JSON in the exact format: {\"translations\":[{\"i\":0,\"t\":\"...\"}]}. Do not include markdown fences or extra text.",
		targetLabel,
	)
	userPrompt := fmt.Sprintf("Source language hint: %s\nTranslate these speech bubbles in reading context:\n%s", sourceLang, string(itemsJSON))

	reqBody := map[string]any{
		"model":       s.cfg.TextModel,
		"temperature": 0.2,
		"messages": []map[string]any{
			{"role": "system", "content": sysPrompt},
			{"role": "user", "content": userPrompt},
		},
	}
	content, _, err := s.doChatCompletion(ctx, reqBody)
	if err != nil {
		return nil, err
	}

	cleaned := stripJSONFences(content)
	var parsed struct {
		Translations []struct {
			I int    `json:"i"`
			T string `json:"t"`
		} `json:"translations"`
	}
	if err := json.Unmarshal([]byte(cleaned), &parsed); err != nil {
		return nil, fmt.Errorf("parse LLM JSON response: %w (raw=%q)", err, truncate(cleaned, 240))
	}

	byIdx := make(map[int]string, len(parsed.Translations))
	for _, item := range parsed.Translations {
		byIdx[item.I] = strings.TrimSpace(item.T)
	}

	out := make([]Block, len(blocks))
	for i, b := range blocks {
		trText := byIdx[i]
		if trText == "" {
			trText = b.Original
		}
		out[i] = Block{
			Box:        b.Box,
			Original:   b.Original,
			Translated: trText,
			BgColor:    b.BgColor,
			TextColor:  b.TextColor,
		}
	}
	return out, nil
}

func (s *Service) callVisionLLM(ctx context.Context, sourceLang, targetLang, imageBase64, mimeType string) ([]Block, error) {
	targetLabel := languageDisplayName(targetLang)
	sysPrompt := fmt.Sprintf(
		"You are an expert manga OCR and translator. Detect all speech bubbles and text boxes on this comic page, read the original text (including vertical Japanese/Chinese/Korean), and translate into natural %s. "+
			"Return ONLY valid JSON: {\"blocks\":[{\"box\":[x1,y1,x2,y2],\"original\":\"...\",\"translated\":\"...\",\"bg_color\":\"#FFFFFF\",\"text_color\":\"#111111\"}]} where box coordinates are normalized floats between 0.0 and 1.0.",
		targetLabel,
	)

	reqBody := map[string]any{
		"model":       s.cfg.VisionModel,
		"temperature": 0.2,
		"messages": []map[string]any{
			{"role": "system", "content": sysPrompt},
			{
				"role": "user",
				"content": []map[string]any{
					{"type": "text", "text": fmt.Sprintf("Source language hint: %s. Detect and translate all bubbles.", sourceLang)},
					{
						"type": "image_url",
						"image_url": map[string]string{
							"url": fmt.Sprintf("data:%s;base64,%s", mimeType, imageBase64),
						},
					},
				},
			},
		},
	}

	content, finishReason, err := s.doChatCompletion(ctx, reqBody)
	if err != nil {
		return nil, fmt.Errorf("%w: %v", ErrNeedsOCRFallback, err)
	}
	if strings.Contains(strings.ToLower(finishReason), "content_filter") || strings.Contains(strings.ToLower(finishReason), "safety") {
		return nil, fmt.Errorf("%w: finish_reason=%s", ErrNeedsOCRFallback, finishReason)
	}

	cleaned := stripJSONFences(content)
	var parsed struct {
		Blocks []Block `json:"blocks"`
	}
	if err := json.Unmarshal([]byte(cleaned), &parsed); err != nil {
		return nil, fmt.Errorf("%w: invalid vision JSON: %v", ErrNeedsOCRFallback, err)
	}

	valid := make([]Block, 0, len(parsed.Blocks))
	for _, b := range parsed.Blocks {
		if strings.TrimSpace(b.Translated) == "" {
			continue
		}
		if b.Box[2] <= b.Box[0] || b.Box[3] <= b.Box[1] {
			continue
		}
		if b.BgColor == "" {
			b.BgColor = "#FFFFFF"
		}
		if b.TextColor == "" {
			b.TextColor = "#111111"
		}
		valid = append(valid, b)
	}
	return valid, nil
}

func (s *Service) doChatCompletion(ctx context.Context, payload map[string]any) (string, string, error) {
	// 9Router defaults to SSE streaming when "stream" is omitted.
	payload["stream"] = false
	bodyBytes, err := json.Marshal(payload)
	if err != nil {
		return "", "", err
	}
	endpoint := s.cfg.BaseURL + "/chat/completions"
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, endpoint, bytes.NewReader(bodyBytes))
	if err != nil {
		return "", "", err
	}
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Authorization", "Bearer "+s.cfg.APIKey)

	resp, err := s.httpClient.Do(req)
	if err != nil {
		return "", "", fmt.Errorf("9router request failed: %w", err)
	}
	defer resp.Body.Close()

	respBytes, err := io.ReadAll(io.LimitReader(resp.Body, 4<<20))
	if err != nil {
		return "", "", err
	}
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return "", "", fmt.Errorf("9router HTTP %d: %s", resp.StatusCode, truncate(string(respBytes), 300))
	}

	trimmed := bytes.TrimSpace(respBytes)
	if bytes.HasPrefix(trimmed, []byte("data:")) || strings.Contains(strings.ToLower(resp.Header.Get("Content-Type")), "text/event-stream") {
		return parseSSEChatCompletion(trimmed)
	}

	var envelope struct {
		Choices []struct {
			FinishReason string `json:"finish_reason"`
			Message      struct {
				Content string `json:"content"`
			} `json:"message"`
		} `json:"choices"`
	}
	if err := json.Unmarshal(trimmed, &envelope); err != nil {
		return "", "", fmt.Errorf("decode 9router response: %w", err)
	}
	if len(envelope.Choices) == 0 {
		return "", "", fmt.Errorf("9router returned empty choices")
	}
	return envelope.Choices[0].Message.Content, envelope.Choices[0].FinishReason, nil
}

func parseSSEChatCompletion(raw []byte) (string, string, error) {
	var content strings.Builder
	var finishReason string
	for _, line := range strings.Split(string(raw), "\n") {
		line = strings.TrimSpace(line)
		if !strings.HasPrefix(line, "data:") {
			continue
		}
		data := strings.TrimSpace(strings.TrimPrefix(line, "data:"))
		if data == "" || data == "[DONE]" {
			continue
		}
		var chunk struct {
			Choices []struct {
				FinishReason string `json:"finish_reason"`
				Delta        struct {
					Content string `json:"content"`
				} `json:"delta"`
			} `json:"choices"`
		}
		if err := json.Unmarshal([]byte(data), &chunk); err != nil {
			continue
		}
		if len(chunk.Choices) > 0 {
			content.WriteString(chunk.Choices[0].Delta.Content)
			if chunk.Choices[0].FinishReason != "" {
				finishReason = chunk.Choices[0].FinishReason
			}
		}
	}
	if content.Len() == 0 {
		return "", finishReason, fmt.Errorf("decode 9router SSE response: empty content")
	}
	return content.String(), finishReason, nil
}

func stripJSONFences(s string) string {
	trimmed := strings.TrimSpace(s)
	if strings.HasPrefix(trimmed, "```") {
		if idx := strings.Index(trimmed, "\n"); idx >= 0 {
			trimmed = trimmed[idx+1:]
		}
		trimmed = strings.TrimSuffix(strings.TrimSpace(trimmed), "```")
	}
	// Extract the outermost JSON object if the model added preamble/postscript text.
	start := strings.Index(trimmed, "{")
	end := strings.LastIndex(trimmed, "}")
	if start >= 0 && end > start {
		return strings.TrimSpace(trimmed[start : end+1])
	}
	return strings.TrimSpace(trimmed)
}

func normalizeLang(lang string) string {
	l := strings.ToLower(strings.TrimSpace(lang))
	switch l {
	case "id", "ind", "indonesian", "indonesia":
		return "id"
	case "en", "eng", "english":
		return "en"
	default:
		if l == "" {
			return "id"
		}
		return l
	}
}

func languageDisplayName(code string) string {
	switch normalizeLang(code) {
	case "id":
		return "Indonesian (Bahasa Indonesia)"
	case "en":
		return "English"
	default:
		return code
	}
}

func truncate(s string, max int) string {
	if len(s) <= max {
		return s
	}
	return s[:max] + "..."
}
