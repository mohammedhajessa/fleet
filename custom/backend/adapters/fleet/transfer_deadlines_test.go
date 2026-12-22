package fleet

import (
	"net/http"
	"net/http/httptest"
	"testing"
	"time"

	"github.com/fleetdm/fleet/v4/server/fleetcustom/contracts"
)

type deadlineRecorder struct {
	*httptest.ResponseRecorder
	readDeadline  time.Time
	writeDeadline time.Time
	readCalls     int
	writeCalls    int
}

func (d *deadlineRecorder) SetReadDeadline(t time.Time) error {
	d.readDeadline = t
	d.readCalls++
	return nil
}

func (d *deadlineRecorder) SetWriteDeadline(t time.Time) error {
	d.writeDeadline = t
	d.writeCalls++
	return nil
}

func TestWithDPCTransferDeadlinesPostAuthOnly(t *testing.T) {
	t.Run("attaches extender on DPC app routes without lifting deadlines prematurely", func(t *testing.T) {
		for _, tc := range []struct {
			prefix string
			path   string
		}{
			{"", "/api/v1/fleet/android_dpc/apps"},
			{"", "/api/v1/fleet/android_dpc/apps/7"},
			{"", "/api/v1/fleet/android_dpc/apps/7/apk"},
			{"/fleet", "/fleet/api/v1/fleet/android_dpc/apps"},
		} {
			rec := &deadlineRecorder{ResponseRecorder: httptest.NewRecorder()}
			var sawPremature bool
			h := WithDPCTransferDeadlines(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				if rec.readCalls != 0 || rec.writeCalls != 0 {
					sawPremature = true
				}
				if err := contracts.ExtendTransferDeadlines(r.Context(), 10*time.Minute, 15*time.Minute); err != nil {
					t.Fatalf("ExtendTransferDeadlines(%s): %v", tc.path, err)
				}
				w.WriteHeader(http.StatusOK)
			}), tc.prefix)

			req := httptest.NewRequest(http.MethodPost, tc.path, nil)
			h.ServeHTTP(rec, req)
			if sawPremature {
				t.Fatalf("%s: deadlines lifted before handler called ExtendTransferDeadlines", tc.path)
			}
			if rec.readCalls != 1 || rec.writeCalls != 1 {
				t.Fatalf("%s: expected 1 read + 1 write deadline call, got read=%d write=%d", tc.path, rec.readCalls, rec.writeCalls)
			}
			if time.Until(rec.readDeadline) < 9*time.Minute || time.Until(rec.writeDeadline) < 14*time.Minute {
				t.Fatalf("%s: deadlines not extended: read=%v write=%v", tc.path, rec.readDeadline, rec.writeDeadline)
			}
		}
	})

	t.Run("leaves unrelated routes without deadline extender", func(t *testing.T) {
		rec := &deadlineRecorder{ResponseRecorder: httptest.NewRecorder()}
		h := WithDPCTransferDeadlines(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			if err := contracts.ExtendTransferDeadlines(r.Context(), 10*time.Minute, 10*time.Minute); err != nil {
				t.Fatalf("unexpected err: %v", err)
			}
			w.WriteHeader(http.StatusOK)
		}), "")
		h.ServeHTTP(rec, httptest.NewRequest(http.MethodPost, "/api/v1/fleet/hosts", nil))
		if rec.readCalls != 0 || rec.writeCalls != 0 {
			t.Fatalf("unrelated route should not receive extender: read=%d write=%d", rec.readCalls, rec.writeCalls)
		}
	})
}
