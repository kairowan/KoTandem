// Loopback-only reference process for tools/benchmark.py.
package main

import (
	"context"
	"crypto/subtle"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"os"
	"time"

	"github.com/jackc/pgx/v5/pgxpool"
)

func main() {
	var config struct {
		Token    string
		Postgres string
	}
	if json.NewDecoder(os.Stdin).Decode(&config) != nil || config.Token == "" {
		panic("missing benchmark input")
	}
	expected := []byte("Bearer " + config.Token)
	var pool *pgxpool.Pool
	if config.Postgres != "" {
		options, err := pgxpool.ParseConfig(config.Postgres)
		if err != nil {
			panic("invalid benchmark connection")
		}
		options.MaxConns = 4
		ctx := context.Background()
		pool, err = pgxpool.NewWithConfig(ctx, options)
		if err != nil || pool.Ping(ctx) != nil {
			panic("benchmark database unavailable")
		}
		defer pool.Close()
	}
	mux := http.NewServeMux()
	mux.HandleFunc("POST /rpc/v1.user.get", func(w http.ResponseWriter, r *http.Request) {
		if subtle.ConstantTimeCompare([]byte(r.Header.Get("Authorization")), expected) != 1 {
			w.WriteHeader(http.StatusUnauthorized)
			return
		}
		var input map[string]string
		decoder := json.NewDecoder(http.MaxBytesReader(w, r.Body, 65536))
		if decoder.Decode(&input) != nil || decoder.Decode(new(any)) != io.EOF {
			w.WriteHeader(http.StatusBadRequest)
			return
		}
		if len(input) != 1 || input["id"] != "10001" {
			w.WriteHeader(http.StatusForbidden)
			return
		}
		id, name := input["id"], "Ada"
		if pool != nil {
			var avatar *string
			err := pool.QueryRow(r.Context(), "SELECT id, username, avatar FROM kotandem.users WHERE id = $1", id).Scan(&id, &name, &avatar)
			if err != nil {
				w.WriteHeader(http.StatusInternalServerError)
				return
			}
		}
		w.Header().Set("Content-Type", "application/json")
		json.NewEncoder(w).Encode(map[string]string{"id": id, "username": name})
	})
	server := http.Server{Handler: mux, ReadTimeout: 10 * time.Second, WriteTimeout: 10 * time.Second}
	listener, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		panic("loopback bind failed")
	}
	fmt.Printf(`{"event":"server.ready","port":%d}`+"\n", listener.Addr().(*net.TCPAddr).Port)
	if err := server.Serve(listener); err != nil && err != http.ErrServerClosed {
		panic("reference server stopped")
	}
}
