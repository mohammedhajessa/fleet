//go:build fleetembedded && !fleetv5

package fleet

import (
	"net/http"

	"github.com/fleetdm/fleet/v4/server/platform/endpointer"
	kithttp "github.com/go-kit/kit/transport/http"
	"github.com/gorilla/mux"
)

type muxRouteAdder struct{ r *mux.Router }

func (m muxRouteAdder) add(method, path string, h http.Handler) {
	m.r.Handle(path, http.HandlerFunc(func(w http.ResponseWriter, req *http.Request) {
		for k, v := range mux.Vars(req) {
			req.SetPathValue(k, v)
		}
		h.ServeHTTP(w, req)
	})).Methods(method)
}

func wrapDPCRoutes(register func(routeAdder)) endpointer.HandlerRoutesFunc {
	return func(r *mux.Router, _ []kithttp.ServerOption) {
		register(muxRouteAdder{r: r})
	}
}
