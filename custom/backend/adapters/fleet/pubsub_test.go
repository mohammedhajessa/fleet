//go:build fleetembedded

package fleet

import (
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func TestNormalizeAndroidPubSubPath(t *testing.T) {
	const path = "/api/v1/fleet/android_enterprise/pubsub"
	for _, prefix := range []string{"", "/fleet"} {
		t.Run("prefix="+prefix, func(t *testing.T) {
			mux := http.NewServeMux()
			mux.HandleFunc("POST "+prefix+path, func(w http.ResponseWriter, r *http.Request) {
				body, err := io.ReadAll(r.Body)
				if err != nil || string(body) != `{"probe":true}` || r.URL.RawQuery != "token=synthetic%2Bfixture" ||
					r.Header.Get("Content-Type") != "application/json" || r.RequestURI != prefix+path+"?token=synthetic%2Bfixture" {
					t.Error("native handler did not receive the original payload, header and query")
				}
				w.WriteHeader(http.StatusBadRequest)
			})
			h := NormalizeAndroidPubSubPath(mux, prefix)
			for _, target := range []string{prefix + path, prefix + "/" + path} {
				r := httptest.NewRequest(http.MethodPost, target+"?token=synthetic%2Bfixture", strings.NewReader(`{"probe":true}`))
				r.Header.Set("Content-Type", "application/json")
				w := httptest.NewRecorder()
				h.ServeHTTP(w, r)
				if w.Code != http.StatusBadRequest || w.Header().Get("Location") != "" {
					t.Errorf("POST %s = %d, want direct dispatch to native handler", target, w.Code)
				}
				if r.URL.Path != target {
					t.Error("normalizer mutated the original request")
				}
			}
		})
	}
}

func TestNormalizeAndroidPubSubPathLeavesOtherRequestsAlone(t *testing.T) {
	for _, v := range []struct{ method, path string }{
		{http.MethodGet, "//api/v1/fleet/android_enterprise/pubsub"},
		{http.MethodPost, "//api/v1/fleet/android_dpc/enroll"},
		{http.MethodPost, "/%2Fapi/v1/fleet/android_enterprise/pubsub"},
		{http.MethodPost, "///api/v1/fleet/android_enterprise/pubsub"},
		{http.MethodPost, "/other//api/v1/fleet/android_enterprise/pubsub"},
	} {
		r := httptest.NewRequest(v.method, v.path, nil)
		next := http.HandlerFunc(func(_ http.ResponseWriter, got *http.Request) {
			if got != r || got.RequestURI != v.path {
				t.Errorf("unexpected rewrite of %s %s", v.method, v.path)
			}
		})
		NormalizeAndroidPubSubPath(next, "").ServeHTTP(httptest.NewRecorder(), r)
	}
}
