//go:build fleetembedded

package fleet

import (
	"context"
	"net/http"
	"net/http/httptest"
	"net/url"
	"reflect"
	"testing"

	"github.com/WatchBeam/clock"
	"github.com/fleetdm/fleet/v4/pkg/mdm"
	native "github.com/fleetdm/fleet/v4/server/fleet"
	"github.com/fleetdm/fleet/v4/server/fleetcustom/contracts"
	mockredis "github.com/fleetdm/fleet/v4/server/mock/redis"
)

type bootstrapStore struct {
	native.AndroidDatastore
	team uint
}

func (s bootstrapStore) VerifyEnrollSecret(_ context.Context, secret string) (*native.EnrollSecret, error) {
	if secret != "fixture" {
		return nil, contracts.ErrDenied
	}
	if s.team == 0 {
		return &native.EnrollSecret{}, nil
	}
	return &native.EnrollSecret{TeamID: &s.team}, nil
}
func (bootstrapStore) AppConfig(context.Context) (*native.AppConfig, error) {
	return &native.AppConfig{}, nil
}
func (bootstrapStore) TeamLite(context.Context, uint) (*native.TeamLite, error) {
	team := new(native.TeamLite)
	team.Config.MDM.MacOSSetup.EnableEndUserAuthentication = true
	return team, nil
}
func (bootstrapStore) GetMDMIdPAccountByUUID(_ context.Context, id string) (*native.MDMIdPAccount, error) {
	if id != "account" {
		return nil, contracts.ErrDenied
	}
	return &native.MDMIdPAccount{}, nil
}

func TestDPCEnrollmentReturnQuery(t *testing.T) {
	request := httptest.NewRequest(http.MethodGet,
		"/enroll?android_provider=fleet_dpc&assignment_to=A%26B%2B1&return_to=https%3A%2F%2Fother.invalid", nil)
	returnURL, err := url.Parse("/enroll?enroll_secret=fixture&fully_managed=true" + DPCEnrollmentReturnQuery(request))
	if err != nil {
		t.Fatal(err)
	}
	want := url.Values{
		"enroll_secret": {"fixture"}, "fully_managed": {"true"},
		"android_provider": {"fleet_dpc"}, "assignment_to": {"A&B+1"},
	}
	if !reflect.DeepEqual(returnURL.Query(), want) {
		t.Fatalf("unexpected enrollment return parameters: %v", returnURL.Query())
	}
	for _, path := range []string{"/enroll?byod=true", "/enroll?android_provider=google&assignment_to=fixture"} {
		if got := DPCEnrollmentReturnQuery(httptest.NewRequest(http.MethodGet, path, nil)); got != "" {
			t.Fatalf("native flow added DPC parameters: %q", got)
		}
	}
}

func TestBootstrapPolicy(t *testing.T) {
	kv, clk := mockredis.NewMemKeyValueStore(), clock.NewMockClock()
	check := BootstrapTeam(bootstrapStore{team: 7}, kv, clk)
	req := httptest.NewRequest("POST", "/bootstrap?idp_session_id=account", nil)
	if _, err := check(req, "fixture"); err == nil {
		t.Fatal("missing cookie")
	}
	if team, err := BootstrapTeam(bootstrapStore{}, kv, clk)(req, "fixture"); err != nil || team != 0 {
		t.Fatal("global secret")
	}
	session, err := mdm.CreateBYODIdPSession(t.Context(), kv, clk, "account")
	if err != nil {
		t.Fatal(err)
	}
	req.AddCookie(&http.Cookie{Name: mdm.BYODIdpCookieName, Value: session})
	if _, err := check(req, "invalid"); err == nil {
		t.Fatal("invalid secret")
	}
	results := make(chan bool, 4)
	for range cap(results) {
		go func() {
			team, err := check(req, "fixture")
			results <- err == nil && team == 7
		}()
	}
	granted := 0
	for range cap(results) {
		if <-results {
			granted++
		}
	}
	if granted != 1 {
		t.Fatalf("expected one session redemption, got %d", granted)
	}
	if _, err := check(req, "fixture"); err == nil {
		t.Fatal("consumed session")
	}
}
