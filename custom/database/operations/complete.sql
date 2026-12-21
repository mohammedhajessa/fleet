UPDATE outbox e JOIN reservations r USING(operation_id)
SET e.completed_at=NOW(6)
WHERE e.event_id=@event AND e.epoch=@epoch AND e.lease_until>NOW(6)
  AND e.completed_at IS NULL AND r.state='active' AND r.generation=e.generation;
SELECT ROW_COUNT();
