package main

import (
	"context"
	"errors"
	"log"
	"net/http"
	"os/signal"
	"path/filepath"
	"syscall"
	"time"

	"mihon-nas-server/internal/api"
	"mihon-nas-server/internal/cache"
	"mihon-nas-server/internal/config"
	"mihon-nas-server/internal/fetcher"
	"mihon-nas-server/internal/index"
	"mihon-nas-server/internal/storage"
	"mihon-nas-server/internal/translate"
)

func main() {
	cfg, err := config.LoadFromEnv()
	if err != nil {
		log.Fatalf("config error: %v", err)
	}

	var store storage.Store
	if cfg.StorageMode == "smb" {
		store = storage.NewSMBStore(storage.SMBConfig{
			Host:             cfg.SMBHost,
			Port:             cfg.SMBPort,
			Share:            cfg.SMBShare,
			Username:         cfg.SMBUsername,
			Password:         cfg.SMBPassword,
			RootSubdir:       cfg.SMBRootSubdir,
			DialTimeout:      cfg.SMBDialTimeout,
			OpTimeout:        cfg.SMBOpTimeout,
			MaxConcurrentSMB: cfg.MaxConcurrentSMB,
		})
	} else {
		store, err = storage.NewLocalStore(cfg.LocalRootDir)
		if err != nil {
			log.Fatalf("local store init: %v", err)
		}
	}
	defer func() { _ = store.Close() }()

	idx, err := index.Open(cfg.DBPath)
	if err != nil {
		log.Fatalf("sqlite index init: %v", err)
	}
	defer func() { _ = idx.Close() }()

	readCache, err := cache.NewChapterCache(cfg.CacheDir, cfg.MaxCacheBytes)
	if err != nil {
		log.Fatalf("read cache init: %v", err)
	}

	fetchMgr, err := fetcher.NewManager(cfg.FetchWorkDir, cfg.MaxFetchJobBytes, store, idx, readCache)
	if err != nil {
		log.Fatalf("fetch manager init: %v", err)
	}
	defer fetchMgr.Close()

	transStore, err := translate.OpenStore(cfg.TranslationDBPath, cfg.FetchWorkDir, store)
	if err != nil {
		log.Fatalf("translation store init: %v", err)
	}
	defer func() { _ = transStore.Close() }()

	translator := translate.NewService(translate.Config{
		BaseURL:              cfg.LLMBaseURL,
		APIKey:               cfg.LLMAPIKey,
		TextModel:            cfg.LLMTextModel,
		TextFallbackModels:   cfg.LLMTextFallbackModels,
		VisionModel:          cfg.LLMVisionModel,
		VisionFallbackModels: cfg.LLMVisionFallbackModels,
		Timeout:              cfg.LLMTimeout,
		ConfigFilePath:       filepath.Join(filepath.Dir(cfg.TranslationDBPath), "translator_config.json"),
	}, transStore)

	translateJobs := translate.NewJobManager(translator, transStore)
	defer translateJobs.Close()

	handler, err := api.NewServer(
		cfg.APIToken,
		cfg.MaxUploadBytes,
		store,
		idx,
		readCache,
		fetchMgr,
		translator,
		translateJobs,
	)
	if err != nil {
		log.Fatalf("api server init: %v", err)
	}

	// If index is empty on boot, perform a background reindex to recover existing NAS files.
	go func() {
		ctx, cancel := context.WithTimeout(context.Background(), 5*time.Minute)
		defer cancel()
		count, err := idx.Count(ctx)
		if err != nil || count > 0 {
			return
		}
		entries, err := store.WalkChapters(ctx)
		if err != nil {
			log.Printf("startup reindex skipped (storage unavailable): %v", err)
			return
		}
		stats, err := idx.ReplaceAll(ctx, entries)
		if err != nil {
			log.Printf("startup reindex failed: %v", err)
			return
		}
		log.Printf("startup reindex complete: total=%d added=%d", stats.Total, stats.Added)
	}()

	httpSrv := &http.Server{
		Addr:              cfg.ListenAddr,
		Handler:           handler,
		ReadHeaderTimeout: 15 * time.Second,
		IdleTimeout:       120 * time.Second,
	}

	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer stop()

	go func() {
		log.Printf("mihon-nas-server v%s listening on %s (storage=%s)", api.ServerVersion, cfg.ListenAddr, cfg.StorageMode)
		if err := httpSrv.ListenAndServe(); err != nil && !errors.Is(err, http.ErrServerClosed) {
			log.Fatalf("http server error: %v", err)
		}
	}()

	<-ctx.Done()
	log.Printf("shutting down mihon-nas-server...")
	shutdownCtx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	_ = httpSrv.Shutdown(shutdownCtx)
}
