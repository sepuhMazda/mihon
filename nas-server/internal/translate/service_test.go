package translate

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"
)

func TestParseSSEChatCompletion(t *testing.T) {
	raw := []byte(
		"data: {\"choices\":[{\"delta\":{\"role\":\"assistant\"},\"finish_reason\":null}]}\n\n" +
			"data: {\"choices\":[{\"delta\":{\"content\":\"```json\\n{\\\"translations\\\":[{\\\"i\\\":0,\\\"t\\\":\\\"Tunggu!\\\"\"},\"finish_reason\":null}]}\n\n" +
			"data: {\"choices\":[{\"delta\":{\"content\":\"}]}\\n```\"},\"finish_reason\":null}]}\n\n" +
			"data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n",
	)

	content, finish, err := parseSSEChatCompletion(raw)
	if err != nil {
		t.Fatalf("parseSSEChatCompletion failed: %v", err)
	}
	if finish != "stop" {
		t.Fatalf("expected finish_reason stop, got %q", finish)
	}
	cleaned := stripJSONFences(content)
	want := `{"translations":[{"i":0,"t":"Tunggu!"}]}`
	if cleaned != want {
		t.Fatalf("cleaned content = %q, want %q", cleaned, want)
	}
}

func TestConfigPersistenceMaskingAndReset(t *testing.T) {
	dir := t.TempDir()
	store, err := OpenStore(filepath.Join(dir, "translations.db"), "", nil)
	if err != nil {
		t.Fatalf("OpenStore: %v", err)
	}
	defer store.Close()

	cfgPath := filepath.Join(dir, "translator_config.json")
	defaultCfg := Config{
		BaseURL:        "http://127.0.0.1:20128/v1",
		APIKey:         "sk-initial-secret-1234",
		TextModel:      "ag/default-model",
		Timeout:        90 * time.Second,
		ConfigFilePath: cfgPath,
	}

	svc := NewService(defaultCfg, store)
	view := svc.GetConfigView()
	if view.UsingOverride {
		t.Fatalf("expected UsingOverride=false initially")
	}
	if !view.APIKeyConfigured || strings.Contains(view.APIKeyMasked, "initial-secret") {
		t.Fatalf("API key mask leaked or wrong: %+v", view)
	}

	// Update models & timeout while leaving api_key empty -> must preserve existing key!
	rawUpdate := `{
		"base_url": "http://100.104.112.122:20128/v1/",
		"api_key": "",
		"text_model": "ag/primary-new",
		"text_fallback_models": ["ag/primary-new", "ag/fb-1", "ag/fb-2", "ag/fb-1"],
		"timeout_sec": 60
	}`
	var req ConfigUpdateRequest
	if err := json.Unmarshal([]byte(rawUpdate), &req); err != nil {
		t.Fatalf("unmarshal update req: %v", err)
	}
	updated, err := svc.UpdateConfig(req)
	if err != nil {
		t.Fatalf("UpdateConfig: %v", err)
	}
	if !updated.UsingOverride {
		t.Fatalf("expected UsingOverride=true")
	}
	if updated.BaseURL != "http://100.104.112.122:20128/v1" {
		t.Fatalf("unexpected BaseURL: %q", updated.BaseURL)
	}
	if len(updated.TextFallbackModels) != 2 || updated.TextFallbackModels[0] != "ag/fb-1" || updated.TextFallbackModels[1] != "ag/fb-2" {
		t.Fatalf("unexpected deduplicated fallbacks: %v", updated.TextFallbackModels)
	}
	if updated.APIKeyMasked != "sk-i...1234" {
		t.Fatalf("expected preserved key mask sk-i...1234, got %q", updated.APIKeyMasked)
	}

	// Verify 0600 file permissions.
	info, err := os.Stat(cfgPath)
	if err != nil {
		t.Fatalf("stat config file: %v", err)
	}
	if info.Mode().Perm() != 0o600 {
		t.Fatalf("expected 0600 permissions, got %o", info.Mode().Perm())
	}

	// Reload in a brand new Service instance and verify persistence.
	svc2 := NewService(defaultCfg, store)
	view2 := svc2.GetConfigView()
	if !view2.UsingOverride || view2.TextModel != "ag/primary-new" || len(view2.TextFallbackModels) != 2 || view2.TimeoutSec != 60 {
		t.Fatalf("reloaded config mismatch: %+v", view2)
	}

	// Invalid URL must be rejected.
	badURL := "ftp://example.com"
	if _, err := svc2.UpdateConfig(ConfigUpdateRequest{BaseURL: &badURL}); err == nil {
		t.Fatalf("expected invalid URL error")
	}

	// Reset restores defaults and removes override file.
	resetView, err := svc2.ResetConfig()
	if err != nil {
		t.Fatalf("ResetConfig: %v", err)
	}
	if resetView.UsingOverride || resetView.TextModel != "ag/default-model" {
		t.Fatalf("unexpected reset view: %+v", resetView)
	}
	if _, err := os.Stat(cfgPath); !os.IsNotExist(err) {
		t.Fatalf("expected config override file to be removed")
	}
}

func TestAutoFallbackCooldownAndFailFast(t *testing.T) {
	dir := t.TempDir()
	store, err := OpenStore(filepath.Join(dir, "translations.db"), "", nil)
	if err != nil {
		t.Fatalf("OpenStore: %v", err)
	}
	defer store.Close()

	var mu sync.Mutex
	var calledModels []string
	var authFail bool

	mockRouter := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/models" {
			_ = json.NewEncoder(w).Encode(map[string]any{
				"data": []map[string]string{
					{"id": "ag/zeta", "owned_by": "test"},
					{"id": "ag/alpha", "owned_by": "test"},
					{"id": "ag/alpha", "owned_by": "test"},
				},
			})
			return
		}
		var body struct {
			Model string `json:"model"`
		}
		_ = json.NewDecoder(r.Body).Decode(&body)
		mu.Lock()
		calledModels = append(calledModels, body.Model)
		isAuthFail := authFail
		mu.Unlock()

		if isAuthFail {
			w.WriteHeader(http.StatusUnauthorized)
			_, _ = w.Write([]byte(`{"error":"invalid api key"}`))
			return
		}

		switch body.Model {
		case "ag/missing-404":
			w.WriteHeader(http.StatusNotFound)
			_, _ = w.Write([]byte(`{"error":"model not found"}`))
		case "ag/rate-limited":
			w.WriteHeader(http.StatusTooManyRequests)
			_, _ = w.Write([]byte(`{"error":"quota exceeded"}`))
		case "ag/healthy":
			w.Header().Set("Content-Type", "application/json")
			_, _ = w.Write([]byte(`{"choices":[{"finish_reason":"stop","message":{"content":"{\"translations\":[{\"i\":0,\"t\":\"Halo dunia!\"}]}"}}]}`))
		default:
			w.WriteHeader(http.StatusInternalServerError)
		}
	}))
	defer mockRouter.Close()

	now := time.Date(2026, 12, 1, 12, 0, 0, 0, time.UTC)
	svc := NewService(Config{
		BaseURL:            mockRouter.URL,
		APIKey:             "sk-test-12345678",
		TextModel:          "ag/missing-404",
		TextFallbackModels: []string{"ag/rate-limited", "ag/healthy"},
		Timeout:            10 * time.Second,
		CooldownDuration:   3 * time.Minute,
	}, store)
	svc.nowFunc = func() time.Time { return now }

	// 1. Verify /models proxy deduplicates and sorts.
	modelsResp, err := svc.ListModels(context.Background())
	if err != nil {
		t.Fatalf("ListModels: %v", err)
	}
	if len(modelsResp.Models) != 2 || modelsResp.Models[0].ID != "ag/alpha" || modelsResp.Models[1].ID != "ag/zeta" {
		t.Fatalf("unexpected models response: %+v", modelsResp)
	}

	// 2. First page triggers failover: missing-404 -> rate-limited -> healthy.
	tr1, err := svc.TranslateBlocks(context.Background(), TranslateBlocksRequest{
		PageHash:   "page1",
		TargetLang: "id",
		Blocks:     []Block{{Box: [4]float64{0, 0, 1, 1}, Original: "Hello"}},
	})
	if err != nil {
		t.Fatalf("TranslateBlocks page1: %v", err)
	}
	if tr1.Engine != "ocr+9router:ag/healthy" || tr1.Blocks[0].Translated != "Halo dunia!" {
		t.Fatalf("unexpected page1 result: %+v", tr1)
	}
	if len(svc.activeCooldowns()) != 2 {
		t.Fatalf("expected 2 models in cooldown, got %+v", svc.activeCooldowns())
	}

	// 3. Second page should skip both cooled-down models and call ag/healthy directly!
	mu.Lock()
	calledModels = nil
	mu.Unlock()

	tr2, err := svc.TranslateBlocks(context.Background(), TranslateBlocksRequest{
		PageHash:   "page2",
		TargetLang: "id",
		Blocks:     []Block{{Box: [4]float64{0, 0, 1, 1}, Original: "Hello 2"}},
	})
	if err != nil {
		t.Fatalf("TranslateBlocks page2: %v", err)
	}
	if tr2.Engine != "ocr+9router:ag/healthy" {
		t.Fatalf("unexpected page2 engine: %q", tr2.Engine)
	}
	mu.Lock()
	if len(calledModels) != 1 || calledModels[0] != "ag/healthy" {
		t.Fatalf("expected page2 to call ONLY ag/healthy due to cooldown, got %v", calledModels)
	}
	mu.Unlock()

	// 4. TestTranslation ignores cooldowns and reports all attempts + fallback_used=true.
	testRes := svc.TestTranslation(context.Background(), TestRequest{TargetLang: "id"})
	if !testRes.OK || !testRes.FallbackUsed || testRes.ModelUsed != "ag/healthy" || len(testRes.Attempts) != 3 {
		t.Fatalf("unexpected test response: %+v", testRes)
	}

	// 5. Auth error (401) must fail fast on the FIRST attempt without trying fallbacks.
	mu.Lock()
	authFail = true
	calledModels = nil
	mu.Unlock()
	now = now.Add(5 * time.Minute) // expire cooldowns

	if _, err := svc.TranslateBlocks(context.Background(), TranslateBlocksRequest{
		PageHash:   "page3",
		TargetLang: "id",
		Blocks:     []Block{{Box: [4]float64{0, 0, 1, 1}, Original: "Hello 3"}},
	}); err == nil {
		t.Fatalf("expected auth error on page3")
	}
	mu.Lock()
	if len(calledModels) != 1 {
		t.Fatalf("expected fail-fast (1 call) on 401, got %d calls: %v", len(calledModels), calledModels)
	}
	mu.Unlock()
}
