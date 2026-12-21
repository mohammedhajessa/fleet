START TRANSACTION;
UPDATE outbox e JOIN reservations r USING(operation_id)
SET e.epoch=e.epoch+1, e.lease_until=NOW(6)+INTERVAL @lease_seconds SECOND
WHERE e.event_id=@event AND r.state='active' AND r.generation=e.generation
  AND @lease_seconds > 0 AND e.completed_at IS NULL
  AND (e.lease_until IS NULL OR e.lease_until<=NOW(6));
SET @claimed=ROW_COUNT();
SELECT epoch FROM outbox WHERE event_id=@event AND @claimed=1;
COMMIT;
