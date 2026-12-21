// Copy into server/service/schedule in a disposable export of the pinned tree.
package schedule

import (
	"context"
	"sync"
	"testing"
	"time"
)

type fixtureLease struct {
	mu       sync.Mutex
	owner    string
	now, end time.Time
	unlocked chan error
}

func (l *fixtureLease) Lock(ctx context.Context, _, owner string, ttl time.Duration) (bool, error) {
	l.mu.Lock()
	defer l.mu.Unlock()
	if err := ctx.Err(); err != nil {
		return false, err
	}
	if l.owner != "" && owner != l.owner && !l.now.After(l.end) {
		return false, nil
	}
	l.owner, l.end = owner, l.now.Add(ttl)
	return true, nil
}

func (l *fixtureLease) Unlock(ctx context.Context, _, owner string) error {
	l.mu.Lock()
	defer l.mu.Unlock()
	err := ctx.Err()
	if err == nil && owner == l.owner {
		l.owner = ""
	}
	l.unlocked <- err
	return err
}

func TestCanceledLeaseContention(t *testing.T) {
	l := &fixtureLease{unlocked: make(chan error, 1)}
	ctx, cancel := context.WithCancel(t.Context())
	first := New(ctx, "fixture", "a", time.Minute, l, nil)
	second := New(t.Context(), "fixture", "b", time.Minute, l, nil)
	ok, stop := first.holdLock(ctx)
	if !ok {
		t.Fatal("first acquisition")
	}
	defer stop()
	cancel()
	select {
	case err := <-l.unlocked:
		if err != context.Canceled {
			t.Fatalf("expected canceled unlock, got %v", err)
		}
	case <-time.After(5 * time.Second):
		t.Fatal("no unlock attempt")
	}
	if second.acquireLock(t.Context()) {
		t.Fatal("early takeover")
	}
	l.mu.Lock()
	l.now = l.end.Add(time.Second)
	l.mu.Unlock()
	if !second.acquireLock(t.Context()) || first.acquireLock(t.Context()) {
		t.Fatal("expected exclusive takeover")
	}
}
