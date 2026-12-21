package android

import (
	"context"
	"database/sql"
	"errors"
	"time"
)

// RunWake processes bounded batches of wake hints independently of command
// delivery. HTTPS polling never reads or waits for this outbox.
func (s Service) RunWake(ctx context.Context) {
	if s.Wake == nil {
		return
	}
	timer := time.NewTicker(time.Second)
	defer timer.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-timer.C:
		case <-s.Wake.kick:
		}
		for range 16 {
			if !s.deliverWake(ctx) {
				break
			}
		}
	}
}

func (s Service) deliverWake(ctx context.Context) bool {
	ctx, cancel := context.WithTimeout(ctx, wakeIOTimeout)
	defer cancel()
	id, scope, err := s.claimWake(ctx)
	if err != nil {
		return false
	}
	if scope != "" {
		reply, err := s.Wake.gateway(ctx, "/wake/signal", scope)
		if err != nil {
			return false
		}
		reply.Close()
	}
	_, err = s.DB.ExecContext(ctx, `DELETE FROM device_command_wakes WHERE command_uuid=?`, id)
	return err == nil
}

func (s Service) claimWake(ctx context.Context) ([]byte, string, error) {
	tx, err := s.DB.BeginTx(ctx, nil)
	if err != nil {
		return nil, "", err
	}
	defer tx.Rollback()
	var id []byte
	err = tx.QueryRowContext(ctx, `SELECT command_uuid FROM device_command_wakes
		WHERE next_attempt<=UTC_TIMESTAMP(6) ORDER BY next_attempt,command_uuid
		LIMIT 1 FOR UPDATE SKIP LOCKED`).Scan(&id)
	if err != nil {
		return nil, "", err
	}
	var uuid string
	var generation uint64
	err = tx.QueryRowContext(ctx, `SELECT BIN_TO_UUID(r.proposed_uuid),r.generation
		FROM device_command_wakes w JOIN device_commands c USING(command_uuid) JOIN reservations r USING(operation_id)
		WHERE w.command_uuid=? AND w.expires_at>UTC_TIMESTAMP(6) AND c.expires_at>UTC_TIMESTAMP(6)
		AND c.generation=r.generation AND c.status='pending' AND r.state='active'`, id).Scan(&uuid, &generation)
	if err != nil && !errors.Is(err, sql.ErrNoRows) {
		return nil, "", err
	}
	if _, err := tx.ExecContext(ctx, `UPDATE device_command_wakes
		SET next_attempt=UTC_TIMESTAMP(6)+INTERVAL 5 SECOND WHERE command_uuid=?`, id); err != nil {
		return nil, "", err
	}
	if err := tx.Commit(); err != nil {
		return nil, "", err
	}
	if uuid == "" {
		return id, "", nil
	}
	return id, wakeScope(uuid, generation), nil
}
