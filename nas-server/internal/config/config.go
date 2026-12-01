package config

import (
	"fmt"
	"os"
	"strconv"
	"strings"
	"time"
)

type Config struct {
	ListenAddr       string
	APIToken         string
	StorageMode      string // "smb" or "local"
	SMBHost          string
	SMBPort          int
	SMBShare         string
	SMBUsername      string
	SMBPassword      string
	SMBRootSubdir    string
	LocalRootDir     string
	DBPath            string
	TranslationDBPath string
	CacheDir          string
	FetchWorkDir      string
	MaxCacheBytes     int64
	MaxUploadBytes    int64
	MaxFetchJobBytes  int64
	SMBDialTimeout    time.Duration
	SMBOpTimeout      time.Duration
	MaxConcurrentSMB  int
	LLMBaseURL              string
	LLMAPIKey               string
	LLMTextModel            string
	LLMTextFallbackModels   []string
	LLMVisionModel          string
	LLMVisionFallbackModels []string
	LLMTimeout              time.Duration
}

func LoadFromEnv() (Config, error) {
	cfg := Config{
		ListenAddr:       envOrDefault("LISTEN_ADDR", ":8790"),
		APIToken:         strings.TrimSpace(os.Getenv("API_TOKEN")),
		StorageMode:      strings.ToLower(envOrDefault("STORAGE_MODE", "smb")),
		SMBHost:          envOrDefault("SMB_HOST", "192.168.50.1"),
		SMBPort:          envIntOrDefault("SMB_PORT", 445),
		SMBShare:         envOrDefault("SMB_SHARE", "Download2"),
		SMBUsername:      os.Getenv("SMB_USERNAME"),
		SMBPassword:      os.Getenv("SMB_PASSWORD"),
		SMBRootSubdir:    strings.Trim(envOrDefault("SMB_ROOT_SUBDIR", "mihon"), "/\\"),
		LocalRootDir:     envOrDefault("LOCAL_ROOT_DIR", "/var/lib/mihon-nas/storage"),
		DBPath:            envOrDefault("DB_PATH", "/var/lib/mihon-nas/index.db"),
		TranslationDBPath: envOrDefault("TRANSLATION_DB_PATH", "/var/lib/mihon-nas/translations.db"),
		CacheDir:          envOrDefault("CACHE_DIR", "/run/mihon-nas/read_cache"),
		FetchWorkDir:      envOrDefault("FETCH_WORK_DIR", "/run/mihon-nas/fetch_work"),
		MaxCacheBytes:     envInt64OrDefault("MAX_CACHE_MB", 128) * 1024 * 1024,
		MaxUploadBytes:    envInt64OrDefault("MAX_UPLOAD_MB", 512) * 1024 * 1024,
		MaxFetchJobBytes:  envInt64OrDefault("MAX_FETCH_JOB_MB", 96) * 1024 * 1024,
		SMBDialTimeout:    time.Duration(envIntOrDefault("SMB_DIAL_TIMEOUT_SEC", 5)) * time.Second,
		SMBOpTimeout:      time.Duration(envIntOrDefault("SMB_OP_TIMEOUT_SEC", 60)) * time.Second,
		MaxConcurrentSMB:  envIntOrDefault("MAX_CONCURRENT_SMB", 2),
		LLMBaseURL:              strings.TrimRight(envOrDefault("LLM_BASE_URL", "http://100.104.112.122:20128/v1"), "/"),
		LLMAPIKey:               strings.TrimSpace(os.Getenv("LLM_API_KEY")),
		LLMTextModel:            strings.TrimSpace(os.Getenv("LLM_TEXT_MODEL")),
		LLMTextFallbackModels:   envCSV("LLM_TEXT_FALLBACK_MODELS"),
		LLMVisionModel:          strings.TrimSpace(os.Getenv("LLM_VISION_MODEL")),
		LLMVisionFallbackModels: envCSV("LLM_VISION_FALLBACK_MODELS"),
		LLMTimeout:              time.Duration(envIntOrDefault("LLM_TIMEOUT_SEC", 90)) * time.Second,
	}

	if cfg.APIToken == "" {
		return cfg, fmt.Errorf("API_TOKEN must be set")
	}
	if cfg.StorageMode != "smb" && cfg.StorageMode != "local" {
		return cfg, fmt.Errorf("STORAGE_MODE must be 'smb' or 'local', got %q", cfg.StorageMode)
	}
	if cfg.StorageMode == "smb" {
		if cfg.SMBHost == "" || cfg.SMBShare == "" || cfg.SMBUsername == "" {
			return cfg, fmt.Errorf("SMB_HOST, SMB_SHARE, and SMB_USERNAME are required in smb mode")
		}
	}
	if cfg.MaxConcurrentSMB < 1 {
		cfg.MaxConcurrentSMB = 1
	}
	return cfg, nil
}

func envOrDefault(key, def string) string {
	if v := strings.TrimSpace(os.Getenv(key)); v != "" {
		return v
	}
	return def
}

func envIntOrDefault(key string, def int) int {
	raw := strings.TrimSpace(os.Getenv(key))
	if raw == "" {
		return def
	}
	v, err := strconv.Atoi(raw)
	if err != nil {
		return def
	}
	return v
}

func envInt64OrDefault(key string, def int64) int64 {
	raw := strings.TrimSpace(os.Getenv(key))
	if raw == "" {
		return def
	}
	v, err := strconv.ParseInt(raw, 10, 64)
	if err != nil {
		return def
	}
	return v
}

func envCSV(key string) []string {
	raw := strings.TrimSpace(os.Getenv(key))
	if raw == "" {
		return nil
	}
	parts := strings.Split(raw, ",")
	out := make([]string, 0, len(parts))
	for _, p := range parts {
		if trimmed := strings.TrimSpace(p); trimmed != "" {
			out = append(out, trimmed)
		}
	}
	return out
}
