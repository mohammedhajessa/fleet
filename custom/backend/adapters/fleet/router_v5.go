//go:build fleetembedded && fleetv5

package fleet

import (
	"net/http"

	"github.com/fleetdm/fleet/v4/server/platform/endpointer"
	kithttp "github.com/go-kit/kit/transport/http"
)

type endpointerRouteAdder struct{ r *endpointer.Router }

func (e endpointerRouteAdder) add(method, path string, h http.Handler) {
	e.r.Handle(endpointer.Route{
		Name:    "fleet_dpc_" + method + "_" + path,
		Methods: []string{method},
		Path:    path,
	}, h)
}

func wrapDPCRoutes(register func(routeAdder)) endpointer.HandlerRoutesFunc {
	return func(r *endpointer.Router, _ []kithttp.ServerOption) {
		register(endpointerRouteAdder{r: r})
	}
}
