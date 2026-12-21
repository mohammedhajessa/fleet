//go:build fleetembedded

package fleet

import (
	"net/http"
	"strings"
)

// NormalizeAndroidPubSubPath lets existing Google subscriptions deliver POSTs
// registered with a trailing slash in Fleet's Server URL. It changes only the
// exact legacy path before ServeMux can redirect it. Fleet's native handler
// still validates the original query token and payload.
func NormalizeAndroidPubSubPath(next http.Handler, prefix string) http.Handler {
	prefix = strings.TrimRight(prefix, "/")
	const suffix = "/api/v1/fleet/android_enterprise/pubsub"
	legacy := prefix + "/" + suffix
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method == http.MethodPost && r.URL.EscapedPath() == legacy {
			r = r.Clone(r.Context())
			r.URL.Path = prefix + suffix
			r.URL.RawPath = ""
			r.RequestURI = r.URL.RequestURI()
		}
		next.ServeHTTP(w, r)
	})
}
