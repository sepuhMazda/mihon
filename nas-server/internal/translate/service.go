package translate

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"sync"
	"time"

	"golang.org/x/sync/singleflight"
)

var (
	ErrTranslatorDisabled = errors.New("server translator is not configured (set LLM_API_KEY and LLM_TEXT_MODEL)")
	ErrNeedsOCRFallback   = errors.New("vision translation refused or unavailable; use OCR text mode")
)

const (
	defaultLLMTimeout      = 90 * time.Second
	defaultModelCooldown   = 3 * time.Minute
	minLLMTimeoutSec       = 10
	maxLLMTimeoutSec       = 300
	defaultTestSampleText  = "おはよう！元気？"
	maxModelsResponseBytes = 4 << 20
)

type Config struct {
	BaseURL              string
	APIKey               string
	TextModel            string
	TextFallbackModels   []string
	VisionModel          string
	VisionFallbackModels []string
	Timeout              time.Duration
	ConfigFilePath       string
	CooldownDuration     time.Duration
}

type ModelCooldownStatus struct {
	Model      string `json:"model"`
	Reason     string `json:"reason"`
	RetryInSec int    `json:"retry_in_sec"`
}

type Status struct {
	Enabled              bool                  `json:"enabled"`
	BaseURL              string                `json:"base_url,omitempty"`
	TextModel            string                `json:"text_model,omitempty"`
	TextFallbackModels   []string              `json:"text_fallback_models,omitempty"`
	VisionModel          string                `json:"vision_model,omitempty"`
	VisionFallbackModels []string              `json:"vision_fallback_models,omitempty"`
	TimeoutSec           int                   `json:"timeout_sec"`
	UsingOverride        bool                  `json:"using_override"`
	Cooldowns            []ModelCooldownStatus `json:"cooldowns,omitempty"`
	CachedPages          int                   `json:"cached_pages"`
}

type ConfigView struct {
	Enabled              bool                  `json:"enabled"`
	BaseURL              string                `json:"base_url"`
	APIKeyConfigured     bool                  `json:"api_key_configured"`
	APIKeyMasked         string                `json:"api_key_masked,omitempty"`
	TextModel            string                `json:"text_model"`
	TextFallbackModels   []string              `json:"text_fallback_models"`
	VisionModel          string                `json:"vision_model"`
	VisionFallbackModels []string              `json:"vision_fallback_models"`
	TimeoutSec           int                   `json:"timeout_sec"`
	UsingOverride        bool                  `json:"using_override"`
	Cooldowns            []ModelCooldownStatus `json:"cooldowns"`
}

type ConfigUpdateRequest struct {
	BaseURL              *string  `json:"base_url,omitempty"`
	APIKey               *string  `json:"api_key,omitempty"`
	TextModel            *string  `json:"text_model,omitempty"`
	TextFallbackModels   []string `json:"text_fallback_models,omitempty"`
	HasTextFallbacks     bool     `json:"-"`
	VisionModel          *string  `json:"vision_model,omitempty"`
	VisionFallbackModels []string `json:"vision_fallback_models,omitempty"`
	HasVisionFallbacks   bool     `json:"-"`
	TimeoutSec           *int     `json:"timeout_sec,omitempty"`
}

// UnmarshalJSON distinguishes omitted fallback slices from explicit empty arrays [].
func (r *ConfigUpdateRequest) UnmarshalJSON(data []byte) error {
	type alias ConfigUpdateRequest
	var aux struct {
		alias
		RawTextFallbacks   json.RawMessage `json:"text_fallback_models"`
		RawVisionFallbacks json.RawMessage `json:"vision_fallback_models"`
	}
	if err := json.Unmarshal(data, &aux); err != nil {
		return err
	}
	*r = ConfigUpdateRequest(aux.alias)
	if len(aux.RawTextFallbacks) > 0 && string(bytes.TrimSpace(aux.RawTextFallbacks)) != "null" {
		r.HasTextFallbacks = true
		var list []string
		if err := json.Unmarshal(aux.RawTextFallbacks, &list); err != nil {
			return fmt.Errorf("invalid text_fallback_models: %w", err)
		}
		r.TextFallbackModels = list
	}
	if len(aux.RawVisionFallbacks) > 0 && string(bytes.TrimSpace(aux.RawVisionFallbacks)) != "null" {
		r.HasVisionFallbacks = true
		var list []string
		if err := json.Unmarshal(aux.RawVisionFallbacks, &list); err != nil {
			return fmt.Errorf("invalid vision_fallback_models: %w", err)
		}
		r.VisionFallbackModels = list
	}
	return nil
}

type ModelInfo struct {
	ID      string `json:"id"`
	OwnedBy string `json:"owned_by,omitempty"`
}

type ModelsResponse struct {
	BaseURL string      `json:"base_url"`
	Models  []ModelInfo `json:"models"`
}

type TestRequest struct {
	TargetLang string `json:"target_lang"`
	Model      string `json:"model"`
}

type ModelAttempt struct {
	Model string `json:"model"`
	OK    bool   `json:"ok"`
	Error string `json:"error,omitempty"`
}

type TestResponse struct {
	OK               bool           `json:"ok"`
	ModelUsed        string         `json:"model_used,omitempty"`
	FallbackUsed     bool           `json:"fallback_used"`
	SampleOriginal   string         `json:"sample_original"`
	SampleTranslated string         `json:"sample_translated,omitempty"`
	LatencyMs        int64          `json:"latency_ms"`
	Error            string         `json:"error,omitempty"`
	Attempts         []ModelAttempt `json:"attempts"`
}

type persistedConfig struct {
	BaseURL              string   `json:"base_url"`
	APIKey               string   `json:"api_key"`
	TextModel            string   `json:"text_model"`
	TextFallbackModels   []string `json:"text_fallback_models"`
	VisionModel          string   `json:"vision_model"`
	VisionFallbackModels []string `json:"vision_fallback_models"`
	TimeoutSec           int      `json:"timeout_sec"`
}

type modelCooldown struct {
	until  time.Time
	reason string
}

type Service struct {
	mu            sync.RWMutex
	defaultCfg    Config
	cfg           Config
	usingOverride bool
	cooldowns     map[string]modelCooldown
	cooldownDur   time.Duration
	nowFunc       func() time.Time

	store      *Store
	httpClient *http.Client
	group      singleflight.Group
}

func NewService(cfg Config, store *Store) *Service {
	norm := normalizeConfig(cfg)
	cdDur := norm.CooldownDuration
	if cdDur <= 0 {
		cdDur = defaultModelCooldown
	}
	s := &Service{
		defaultCfg:  norm,
		cfg:         norm,
		cooldowns:   make(map[string]modelCooldown),
		cooldownDur: cdDur,
		nowFunc:     time.Now,
		store:       store,
		httpClient:  &http.Client{},
	}
	if norm.ConfigFilePath != "" {
		if err := s.loadPersistedConfig(); err != nil && !os.IsNotExist(err) {
			log.Printf("translator config load warning (%s): %v", norm.ConfigFilePath, err)
		}
	}
	return s
}

func (s *Service) snapshotConfig() (Config, bool) {
	s.mu.RLock()
	defer s.mu.RUnlock()
	cp := s.cfg
	cp.TextFallbackModels = append([]string(nil), s.cfg.TextFallbackModels...)
	cp.VisionFallbackModels = append([]string(nil), s.cfg.VisionFallbackModels...)
	return cp, s.usingOverride
}

func (s *Service) IsEnabled() bool {
	cfg, _ := s.snapshotConfig()
	return isConfigEnabled(cfg)
}

func isConfigEnabled(cfg Config) bool {
	return cfg.BaseURL != "" && cfg.APIKey != "" && len(buildModelChain(cfg.TextModel, cfg.TextFallbackModels)) > 0
}

func (s *Service) Status(ctx context.Context) Status {
	cfg, usingOverride := s.snapshotConfig()
	var count int
	if s.store != nil {
		count, _ = s.store.Count(ctx)
	}
	return Status{
		Enabled:              isConfigEnabled(cfg),
		BaseURL:              cfg.BaseURL,
		TextModel:            cfg.TextModel,
		TextFallbackModels:   cfg.TextFallbackModels,
		VisionModel:          cfg.VisionModel,
		VisionFallbackModels: cfg.VisionFallbackModels,
		TimeoutSec:           int(cfg.Timeout / time.Second),
		UsingOverride:        usingOverride,
		Cooldowns:            s.activeCooldowns(),
		CachedPages:          count,
	}
}

func (s *Service) GetConfigView() ConfigView {
	cfg, usingOverride := s.snapshotConfig()
	textFB := cfg.TextFallbackModels
	if textFB == nil {
		textFB = []string{}
	}
	visionFB := cfg.VisionFallbackModels
	if visionFB == nil {
		visionFB = []string{}
	}
	return ConfigView{
		Enabled:              isConfigEnabled(cfg),
		BaseURL:              cfg.BaseURL,
		APIKeyConfigured:     cfg.APIKey != "",
		APIKeyMasked:         maskAPIKey(cfg.APIKey),
		TextModel:            cfg.TextModel,
		TextFallbackModels:   textFB,
		VisionModel:          cfg.VisionModel,
		VisionFallbackModels: visionFB,
		TimeoutSec:           int(cfg.Timeout / time.Second),
		UsingOverride:        usingOverride,
		Cooldowns:            s.activeCooldowns(),
	}
}

func (s *Service) UpdateConfig(req ConfigUpdateRequest) (ConfigView, error) {
	s.mu.Lock()
	defer s.mu.Unlock()

	next := s.cfg
	next.TextFallbackModels = append([]string(nil), s.cfg.TextFallbackModels...)
	next.VisionFallbackModels = append([]string(nil), s.cfg.VisionFallbackModels...)

	if req.BaseURL != nil {
		cleaned, err := validateBaseURL(*req.BaseURL)
		if err != nil {
			return ConfigView{}, err
		}
		next.BaseURL = cleaned
	}
	if req.APIKey != nil {
		if trimmed := strings.TrimSpace(*req.APIKey); trimmed != "" {
			next.APIKey = trimmed
		}
	}
	if req.TextModel != nil {
		next.TextModel = strings.TrimSpace(*req.TextModel)
	}
	if req.HasTextFallbacks {
		next.TextFallbackModels = req.TextFallbackModels
	}
	if req.VisionModel != nil {
		next.VisionModel = strings.TrimSpace(*req.VisionModel)
	}
	if req.HasVisionFallbacks {
		next.VisionFallbackModels = req.VisionFallbackModels
	}
	if req.TimeoutSec != nil {
		sec := *req.TimeoutSec
		if sec <= 0 {
			sec = int(defaultLLMTimeout / time.Second)
		}
		if sec < minLLMTimeoutSec || sec > maxLLMTimeoutSec {
			return ConfigView{}, fmt.Errorf("timeout_sec must be between %d and %d", minLLMTimeoutSec, maxLLMTimeoutSec)
		}
		next.Timeout = time.Duration(sec) * time.Second
	}

	next = normalizeConfig(next)
	if next.BaseURL != "" {
		if _, err := validateBaseURL(next.BaseURL); err != nil {
			return ConfigView{}, err
		}
	}

	if next.ConfigFilePath != "" {
		if err := writePersistedConfig(next.ConfigFilePath, next); err != nil {
			return ConfigView{}, fmt.Errorf("persist translator config: %w", err)
		}
	}

	s.cfg = next
	s.usingOverride = true
	// Clear stale cooldowns whenever config changes so new or reordered models are tried fresh.
	s.cooldowns = make(map[string]modelCooldown)
	return s.configViewLocked(), nil
}

func (s *Service) ResetConfig() (ConfigView, error) {
	s.mu.Lock()
	defer s.mu.Unlock()

	if s.defaultCfg.ConfigFilePath != "" {
		if err := os.Remove(s.defaultCfg.ConfigFilePath); err != nil && !os.IsNotExist(err) {
			return ConfigView{}, fmt.Errorf("remove translator config override: %w", err)
		}
	}
	s.cfg = normalizeConfig(s.defaultCfg)
	s.usingOverride = false
	s.cooldowns = make(map[string]modelCooldown)
	return s.configViewLocked(), nil
}

func (s *Service) configViewLocked() ConfigView {
	textFB := append([]string(nil), s.cfg.TextFallbackModels...)
	if textFB == nil {
		textFB = []string{}
	}
	visionFB := append([]string(nil), s.cfg.VisionFallbackModels...)
	if visionFB == nil {
		visionFB = []string{}
	}
	return ConfigView{
		Enabled:              isConfigEnabled(s.cfg),
		BaseURL:              s.cfg.BaseURL,
		APIKeyConfigured:     s.cfg.APIKey != "",
		APIKeyMasked:         maskAPIKey(s.cfg.APIKey),
		TextModel:            s.cfg.TextModel,
		TextFallbackModels:   textFB,
		VisionModel:          s.cfg.VisionModel,
		VisionFallbackModels: visionFB,
		TimeoutSec:           int(s.cfg.Timeout / time.Second),
		UsingOverride:        s.usingOverride,
		Cooldowns:            s.activeCooldownsLocked(),
	}
}

func (s *Service) ListModels(ctx context.Context) (ModelsResponse, error) {
	cfg, _ := s.snapshotConfig()
	if cfg.BaseURL == "" {
		return ModelsResponse{}, fmt.Errorf("LLM base URL is not configured")
	}
	reqCtx, cancel := context.WithTimeout(ctx, 20*time.Second)
	defer cancel()

	endpoint := cfg.BaseURL + "/models"
	req, err := http.NewRequestWithContext(reqCtx, http.MethodGet, endpoint, nil)
	if err != nil {
		return ModelsResponse{}, err
	}
	if cfg.APIKey != "" {
		req.Header.Set("Authorization", "Bearer "+cfg.APIKey)
	}

	resp, err := s.httpClient.Do(req)
	if err != nil {
		return ModelsResponse{}, fmt.Errorf("fetch models from 9router failed: %w", err)
	}
	defer resp.Body.Close()

	body, err := io.ReadAll(io.LimitReader(resp.Body, maxModelsResponseBytes))
	if err != nil {
		return ModelsResponse{}, err
	}
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return ModelsResponse{}, fmt.Errorf("9router /models HTTP %d: %s", resp.StatusCode, truncate(string(body), 300))
	}

	var envelope struct {
		Data   []ModelInfo `json:"data"`
		Models []ModelInfo `json:"models"`
	}
	if err := json.Unmarshal(body, &envelope); err != nil {
		return ModelsResponse{}, fmt.Errorf("decode /models response: %w", err)
	}
	raw := envelope.Data
	if len(raw) == 0 {
		raw = envelope.Models
	}

	seen := make(map[string]struct{}, len(raw))
	models := make([]ModelInfo, 0, len(raw))
	for _, m := range raw {
		id := strings.TrimSpace(m.ID)
		if id == "" {
			continue
		}
		if _, dup := seen[id]; dup {
			continue
		}
		seen[id] = struct{}{}
		models = append(models, ModelInfo{
			ID:      id,
			OwnedBy: strings.TrimSpace(m.OwnedBy),
		})
	}
	sort.Slice(models, func(i, j int) bool {
		return models[i].ID < models[j].ID
	})

	return ModelsResponse{
		BaseURL: cfg.BaseURL,
		Models:  models,
	}, nil
}

func (s *Service) TestTranslation(ctx context.Context, req TestRequest) TestResponse {
	targetLang := normalizeLang(req.TargetLang)
	sample := defaultTestSampleText
	start := time.Now()

	cfg, _ := s.snapshotConfig()
	resp := TestResponse{
		SampleOriginal: sample,
		Attempts:       []ModelAttempt{},
	}

	if cfg.BaseURL == "" || cfg.APIKey == "" {
		resp.Error = ErrTranslatorDisabled.Error()
		resp.LatencyMs = time.Since(start).Milliseconds()
		return resp
	}

	var chain []string
	primary := cfg.TextModel
	if custom := strings.TrimSpace(req.Model); custom != "" {
		chain = []string{custom}
		primary = custom
	} else {
		chain = buildModelChain(cfg.TextModel, cfg.TextFallbackModels)
	}
	if len(chain) == 0 {
		resp.Error = ErrTranslatorDisabled.Error()
		resp.LatencyMs = time.Since(start).Milliseconds()
		return resp
	}

	sampleBlocks := []Block{{
		Box:      [4]float64{0, 0, 1, 1},
		Original: sample,
	}}
	// Explicit test requests ignore existing cooldowns so the user can verify whether a model recovered.
	translated, usedModel, attempts, err := s.runTextModels(ctx, cfg, chain, "ja", targetLang, sampleBlocks, false)
	resp.LatencyMs = time.Since(start).Milliseconds()
	resp.Attempts = attempts
	if err != nil {
		resp.Error = err.Error()
		return resp
	}

	resp.OK = true
	resp.ModelUsed = usedModel
	resp.FallbackUsed = primary != "" && usedModel != primary
	if len(translated) > 0 {
		resp.SampleTranslated = translated[0].Translated
	}
	return resp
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

	cfg, _ := s.snapshotConfig()
	if !isConfigEnabled(cfg) {
		return nil, ErrTranslatorDisabled
	}

	sfKey := fmt.Sprintf("blocks:%s:%s:%v", strings.ToLower(req.PageHash), targetLang, req.Force)
	val, err, _ := s.group.Do(sfKey, func() (any, error) {
		if !req.Force {
			if cached, ok, err := s.store.Get(ctx, req.PageHash, targetLang); err == nil && ok {
				return cached, nil
			}
		}

		chain := buildModelChain(cfg.TextModel, cfg.TextFallbackModels)
		translated, usedModel, _, err := s.runTextModels(ctx, cfg, chain, sourceLang, targetLang, req.Blocks, true)
		if err != nil {
			return nil, err
		}

		tr := PageTranslation{
			PageHash:   strings.ToLower(req.PageHash),
			TargetLang: targetLang,
			SourceLang: sourceLang,
			Engine:     "ocr+9router:" + usedModel,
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

	cfg, _ := s.snapshotConfig()
	visionChain := buildModelChain(cfg.VisionModel, cfg.VisionFallbackModels)
	if cfg.BaseURL == "" || cfg.APIKey == "" || len(visionChain) == 0 {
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
		blocks, usedModel, err := s.runVisionModels(ctx, cfg, visionChain, sourceLang, targetLang, req.ImageBase64, mimeType)
		if err != nil {
			return nil, err
		}
		tr := PageTranslation{
			PageHash:   strings.ToLower(req.PageHash),
			TargetLang: targetLang,
			SourceLang: sourceLang,
			Engine:     "vision+9router:" + usedModel,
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

func (s *Service) runTextModels(
	ctx context.Context,
	cfg Config,
	chain []string,
	sourceLang string,
	targetLang string,
	blocks []Block,
	respectCooldown bool,
) ([]Block, string, []ModelAttempt, error) {
	ordered := chain
	if respectCooldown {
		ordered = s.prioritizeByHealth(chain)
	}

	attempts := make([]ModelAttempt, 0, len(ordered))
	var lastErr error

	for idx, model := range ordered {
		if ctx.Err() != nil {
			return nil, "", attempts, ctx.Err()
		}

		translated, httpStatus, refusal, err := s.callTextLLM(ctx, cfg, model, sourceLang, targetLang, blocks)
		if err == nil {
			s.clearCooldown(model)
			attempts = append(attempts, ModelAttempt{Model: model, OK: true})
			if idx > 0 {
				log.Printf("translate text failover succeeded using %s (attempt %d/%d)", model, idx+1, len(ordered))
			}
			return translated, model, attempts, nil
		}

		lastErr = err
		attempts = append(attempts, ModelAttempt{Model: model, OK: false, Error: err.Error()})

		// Fail fast on parent context cancellation or invalid credentials.
		if ctx.Err() != nil || httpStatus == http.StatusUnauthorized || httpStatus == http.StatusForbidden {
			return nil, "", attempts, err
		}

		if shouldMarkCooldown(httpStatus, refusal, err) {
			s.markCooldown(model, err.Error())
		}
		if idx < len(ordered)-1 {
			log.Printf("translate text model %s failed (%v); failing over to next model", model, err)
		}
	}

	return nil, "", attempts, fmt.Errorf("all text models failed (last error: %w)", lastErr)
}

func (s *Service) runVisionModels(
	ctx context.Context,
	cfg Config,
	chain []string,
	sourceLang string,
	targetLang string,
	imageBase64 string,
	mimeType string,
) ([]Block, string, error) {
	ordered := s.prioritizeByHealth(chain)
	var lastErr error

	for idx, model := range ordered {
		if ctx.Err() != nil {
			return nil, "", ctx.Err()
		}
		blocks, httpStatus, refusal, err := s.callVisionLLM(ctx, cfg, model, sourceLang, targetLang, imageBase64, mimeType)
		if err == nil {
			s.clearCooldown(model)
			if idx > 0 {
				log.Printf("translate vision failover succeeded using %s (attempt %d/%d)", model, idx+1, len(ordered))
			}
			return blocks, model, nil
		}
		lastErr = err
		if ctx.Err() != nil || httpStatus == http.StatusUnauthorized || httpStatus == http.StatusForbidden {
			return nil, "", err
		}
		if shouldMarkCooldown(httpStatus, refusal, err) {
			s.markCooldown(model, err.Error())
		}
		if idx < len(ordered)-1 {
			log.Printf("translate vision model %s failed (%v); failing over to next model", model, err)
		}
	}

	return nil, "", fmt.Errorf("%w: %v", ErrNeedsOCRFallback, lastErr)
}

func (s *Service) callTextLLM(
	ctx context.Context,
	cfg Config,
	model string,
	sourceLang string,
	targetLang string,
	blocks []Block,
) ([]Block, int, bool, error) {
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
		"model":       model,
		"temperature": 0.2,
		"messages": []map[string]any{
			{"role": "system", "content": sysPrompt},
			{"role": "user", "content": userPrompt},
		},
	}
	content, finishReason, httpStatus, err := s.doChatCompletion(ctx, cfg, reqBody)
	if err != nil {
		return nil, httpStatus, false, err
	}
	if isSafetyRefusal(finishReason) {
		return nil, httpStatus, true, fmt.Errorf("model %s refused content (finish_reason=%s)", model, finishReason)
	}

	cleaned := stripJSONFences(content)
	var parsed struct {
		Translations []struct {
			I int    `json:"i"`
			T string `json:"t"`
		} `json:"translations"`
	}
	if err := json.Unmarshal([]byte(cleaned), &parsed); err != nil {
		return nil, httpStatus, true, fmt.Errorf("parse LLM JSON response (%s): %w (raw=%q)", model, err, truncate(cleaned, 240))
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
	return out, httpStatus, false, nil
}

func (s *Service) callVisionLLM(
	ctx context.Context,
	cfg Config,
	model string,
	sourceLang string,
	targetLang string,
	imageBase64 string,
	mimeType string,
) ([]Block, int, bool, error) {
	targetLabel := languageDisplayName(targetLang)
	sysPrompt := fmt.Sprintf(
		"You are an expert manga OCR and translator. Detect all speech bubbles and text boxes on this comic page, read the original text (including vertical Japanese/Chinese/Korean), and translate into natural %s. "+
			"Return ONLY valid JSON: {\"blocks\":[{\"box\":[x1,y1,x2,y2],\"original\":\"...\",\"translated\":\"...\",\"bg_color\":\"#FFFFFF\",\"text_color\":\"#111111\"}]} where box coordinates are normalized floats between 0.0 and 1.0.",
		targetLabel,
	)

	reqBody := map[string]any{
		"model":       model,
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

	content, finishReason, httpStatus, err := s.doChatCompletion(ctx, cfg, reqBody)
	if err != nil {
		return nil, httpStatus, false, err
	}
	if isSafetyRefusal(finishReason) {
		return nil, httpStatus, true, fmt.Errorf("finish_reason=%s", finishReason)
	}

	cleaned := stripJSONFences(content)
	var parsed struct {
		Blocks []Block `json:"blocks"`
	}
	if err := json.Unmarshal([]byte(cleaned), &parsed); err != nil {
		return nil, httpStatus, true, fmt.Errorf("invalid vision JSON: %v", err)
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
	return valid, httpStatus, false, nil
}

func (s *Service) doChatCompletion(ctx context.Context, cfg Config, payload map[string]any) (string, string, int, error) {
	// 9Router defaults to SSE streaming when "stream" is omitted.
	payload["stream"] = false
	bodyBytes, err := json.Marshal(payload)
	if err != nil {
		return "", "", 0, err
	}

	timeout := cfg.Timeout
	if timeout <= 0 {
		timeout = defaultLLMTimeout
	}
	attemptCtx, cancel := context.WithTimeout(ctx, timeout)
	defer cancel()

	endpoint := cfg.BaseURL + "/chat/completions"
	req, err := http.NewRequestWithContext(attemptCtx, http.MethodPost, endpoint, bytes.NewReader(bodyBytes))
	if err != nil {
		return "", "", 0, err
	}
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Authorization", "Bearer "+cfg.APIKey)

	resp, err := s.httpClient.Do(req)
	if err != nil {
		return "", "", 0, fmt.Errorf("9router request failed: %w", err)
	}
	defer resp.Body.Close()

	respBytes, err := io.ReadAll(io.LimitReader(resp.Body, 4<<20))
	if err != nil {
		return "", "", resp.StatusCode, err
	}
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return "", "", resp.StatusCode, fmt.Errorf("9router HTTP %d: %s", resp.StatusCode, truncate(string(respBytes), 300))
	}

	trimmed := bytes.TrimSpace(respBytes)
	if bytes.HasPrefix(trimmed, []byte("data:")) || strings.Contains(strings.ToLower(resp.Header.Get("Content-Type")), "text/event-stream") {
		content, finish, parseErr := parseSSEChatCompletion(trimmed)
		return content, finish, resp.StatusCode, parseErr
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
		return "", "", resp.StatusCode, fmt.Errorf("decode 9router response: %w", err)
	}
	if len(envelope.Choices) == 0 {
		return "", "", resp.StatusCode, fmt.Errorf("9router returned empty choices")
	}
	return envelope.Choices[0].Message.Content, envelope.Choices[0].FinishReason, resp.StatusCode, nil
}

func (s *Service) prioritizeByHealth(chain []string) []string {
	now := s.nowFunc()
	s.mu.RLock()
	healthy := make([]string, 0, len(chain))
	cooled := make([]string, 0)
	for _, m := range chain {
		if cd, ok := s.cooldowns[m]; ok && now.Before(cd.until) {
			cooled = append(cooled, m)
		} else {
			healthy = append(healthy, m)
		}
	}
	s.mu.RUnlock()
	return append(healthy, cooled...)
}

func (s *Service) markCooldown(model, reason string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.cooldowns[model] = modelCooldown{
		until:  s.nowFunc().Add(s.cooldownDur),
		reason: truncate(reason, 180),
	}
}

func (s *Service) clearCooldown(model string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	delete(s.cooldowns, model)
}

func (s *Service) activeCooldowns() []ModelCooldownStatus {
	s.mu.RLock()
	defer s.mu.RUnlock()
	return s.activeCooldownsLocked()
}

func (s *Service) activeCooldownsLocked() []ModelCooldownStatus {
	now := s.nowFunc()
	out := make([]ModelCooldownStatus, 0, len(s.cooldowns))
	for model, cd := range s.cooldowns {
		rem := cd.until.Sub(now)
		if rem <= 0 {
			continue
		}
		sec := int(rem.Seconds())
		if sec < 1 {
			sec = 1
		}
		out = append(out, ModelCooldownStatus{
			Model:      model,
			Reason:     cd.reason,
			RetryInSec: sec,
		})
	}
	sort.Slice(out, func(i, j int) bool {
		return out[i].Model < out[j].Model
	})
	return out
}

func shouldMarkCooldown(httpStatus int, refusalOrParseErr bool, err error) bool {
	if refusalOrParseErr {
		// Content filter or occasional JSON formatting hiccup is page-specific; fail over without poisoning the model.
		return false
	}
	if httpStatus == 0 {
		// Transport error or per-attempt timeout.
		return true
	}
	if httpStatus == http.StatusNotFound || httpStatus == http.StatusTooManyRequests || httpStatus >= 500 {
		return true
	}
	if httpStatus == http.StatusBadRequest && err != nil {
		lower := strings.ToLower(err.Error())
		if strings.Contains(lower, "model") || strings.Contains(lower, "not found") || strings.Contains(lower, "unavailable") || strings.Contains(lower, "quota") {
			return true
		}
	}
	return false
}

func isSafetyRefusal(finishReason string) bool {
	lower := strings.ToLower(finishReason)
	return strings.Contains(lower, "content_filter") || strings.Contains(lower, "safety")
}

func (s *Service) loadPersistedConfig() error {
	raw, err := os.ReadFile(s.defaultCfg.ConfigFilePath)
	if err != nil {
		return err
	}
	var p persistedConfig
	if err := json.Unmarshal(raw, &p); err != nil {
		return err
	}
	merged := s.defaultCfg
	if strings.TrimSpace(p.BaseURL) != "" {
		if cleaned, err := validateBaseURL(p.BaseURL); err == nil {
			merged.BaseURL = cleaned
		}
	}
	if strings.TrimSpace(p.APIKey) != "" {
		merged.APIKey = strings.TrimSpace(p.APIKey)
	}
	merged.TextModel = strings.TrimSpace(p.TextModel)
	merged.TextFallbackModels = p.TextFallbackModels
	merged.VisionModel = strings.TrimSpace(p.VisionModel)
	merged.VisionFallbackModels = p.VisionFallbackModels
	if p.TimeoutSec >= minLLMTimeoutSec && p.TimeoutSec <= maxLLMTimeoutSec {
		merged.Timeout = time.Duration(p.TimeoutSec) * time.Second
	}
	s.cfg = normalizeConfig(merged)
	s.usingOverride = true
	return nil
}

func writePersistedConfig(path string, cfg Config) error {
	if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil {
		return err
	}
	payload := persistedConfig{
		BaseURL:              cfg.BaseURL,
		APIKey:               cfg.APIKey,
		TextModel:            cfg.TextModel,
		TextFallbackModels:   cfg.TextFallbackModels,
		VisionModel:          cfg.VisionModel,
		VisionFallbackModels: cfg.VisionFallbackModels,
		TimeoutSec:           int(cfg.Timeout / time.Second),
	}
	data, err := json.MarshalIndent(payload, "", "  ")
	if err != nil {
		return err
	}
	tmp := fmt.Sprintf("%s.tmp.%d", path, time.Now().UnixNano())
	if err := os.WriteFile(tmp, data, 0o600); err != nil {
		return err
	}
	if err := os.Rename(tmp, path); err != nil {
		_ = os.Remove(tmp)
		return err
	}
	return nil
}

func normalizeConfig(cfg Config) Config {
	cfg.BaseURL = strings.TrimRight(strings.TrimSpace(cfg.BaseURL), "/")
	cfg.APIKey = strings.TrimSpace(cfg.APIKey)
	cfg.TextModel = strings.TrimSpace(cfg.TextModel)
	cfg.VisionModel = strings.TrimSpace(cfg.VisionModel)
	cfg.TextFallbackModels = cleanFallbackModels(cfg.TextModel, cfg.TextFallbackModels)
	cfg.VisionFallbackModels = cleanFallbackModels(cfg.VisionModel, cfg.VisionFallbackModels)
	if cfg.Timeout <= 0 {
		cfg.Timeout = defaultLLMTimeout
	}
	return cfg
}

func cleanFallbackModels(primary string, fallbacks []string) []string {
	seen := make(map[string]struct{}, len(fallbacks)+1)
	if primary != "" {
		seen[primary] = struct{}{}
	}
	out := make([]string, 0, len(fallbacks))
	for _, m := range fallbacks {
		trimmed := strings.TrimSpace(m)
		if trimmed == "" {
			continue
		}
		if _, dup := seen[trimmed]; dup {
			continue
		}
		seen[trimmed] = struct{}{}
		out = append(out, trimmed)
	}
	return out
}

func buildModelChain(primary string, fallbacks []string) []string {
	out := make([]string, 0, len(fallbacks)+1)
	seen := make(map[string]struct{}, len(fallbacks)+1)
	if p := strings.TrimSpace(primary); p != "" {
		out = append(out, p)
		seen[p] = struct{}{}
	}
	for _, fb := range fallbacks {
		if trimmed := strings.TrimSpace(fb); trimmed != "" {
			if _, dup := seen[trimmed]; !dup {
				seen[trimmed] = struct{}{}
				out = append(out, trimmed)
			}
		}
	}
	return out
}

func validateBaseURL(raw string) (string, error) {
	trimmed := strings.TrimRight(strings.TrimSpace(raw), "/")
	if trimmed == "" {
		return "", fmt.Errorf("base_url must not be empty")
	}
	u, err := url.Parse(trimmed)
	if err != nil {
		return "", fmt.Errorf("invalid base_url: %w", err)
	}
	if u.Scheme != "http" && u.Scheme != "https" {
		return "", fmt.Errorf("base_url must use http or https")
	}
	if u.Host == "" {
		return "", fmt.Errorf("base_url must include a valid host")
	}
	return trimmed, nil
}

func maskAPIKey(key string) string {
	k := strings.TrimSpace(key)
	if k == "" {
		return ""
	}
	if len(k) <= 8 {
		return "****"
	}
	return k[:4] + "..." + k[len(k)-4:]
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
