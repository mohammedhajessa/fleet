package android

import (
	"context"
	"net/http"

	"github.com/fleetdm/fleet/v4/server/fleetcustom/contracts"
)

// VerifyBindingHTTP proves the existing enrollment on a proposed endpoint
// without updating liveness, projecting inventory, or handing out commands.
func (h Handler) VerifyBindingHTTP(w http.ResponseWriter, r *http.Request) {
	signed, err := h.authenticateSignature(w, r, 1024)
	if err != nil {
		respond(w, nil, err)
		return
	}
	var input struct {
		EnrollmentID string `json:"enrollment_id"`
	}
	if err := decode(w, r, &input); err != nil || input.EnrollmentID == "" || len(input.EnrollmentID) > 255 {
		respond(w, nil, ErrInvalid)
		return
	}
	receipt, err := h.verifyBinding(r.Context(), signed, input.EnrollmentID)
	respond(w, receipt, err)
}

func (s Service) verifyBinding(ctx context.Context, signed *signedDevice, expected string) (*trustedEnrollmentReceipt, error) {
	tx, err := s.DB.BeginTx(ctx, nil)
	if err != nil {
		return nil, err
	}
	defer tx.Rollback()
	operation, mode, host, err := s.lockDevice(ctx, tx, deviceCredential{signed: signed})
	if err != nil {
		return nil, err
	}
	// Trusted clients store the host UUID as their identity. Recovered legacy
	// clients keep their original enrollment identifier, which need not be a UUID.
	if expected != host.UUID {
		var enrolled string
		if err := tx.QueryRowContext(ctx, `SELECT live_device FROM enrollment WHERE operation_id=? FOR UPDATE`, operation).Scan(&enrolled); err != nil {
			return nil, err
		}
		if enrolled != expected {
			return nil, contracts.ErrDenied
		}
	}
	return trustedReceipt(host.UUID, signed.keyID, mode), nil
}
