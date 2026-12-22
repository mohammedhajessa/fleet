package fleet

import (
	"net/http"
	"strings"
	"time"

	"github.com/fleetdm/fleet/v4/server/fleetcustom/contracts"
)

// WithDPCTransferDeadlines attaches a raw http.ResponseController deadline
// extender to requests targeting DPC APK upload/download endpoints.
//
// It must wrap the outermost handler before promhttp/otel wrap the
// ResponseWriter (which strips Unwrap()). It never extends deadlines on its
// own; individual handlers invoke contracts.ExtendTransferDeadlines only after
// authenticating and authorizing the caller.
func WithDPCTransferDeadlines(next http.Handler, prefix string) http.Handler {
	appsPrefix := strings.TrimRight(prefix, "/") + "/api/v1/fleet/android_dpc/apps"
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		path := r.URL.Path
		if path == appsPrefix || strings.HasPrefix(path, appsPrefix+"/") {
			rc := http.NewResponseController(w)
			ctx := contracts.WithTransferDeadlineExtender(r.Context(), func(readTimeout, writeTimeout time.Duration) error {
				now := time.Now()
				var firstErr error
				if readTimeout > 0 {
					if err := rc.SetReadDeadline(now.Add(readTimeout)); err != nil && firstErr == nil {
						firstErr = err
					}
				}
				if writeTimeout > 0 {
					if err := rc.SetWriteDeadline(now.Add(writeTimeout)); err != nil && firstErr == nil {
						firstErr = err
					}
				}
				return firstErr
			})
			r = r.WithContext(ctx)
		}
		next.ServeHTTP(w, r)
	})
}
