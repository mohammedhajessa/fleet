-- Input is a trusted primary-lookup result. An unavailable lookup is not deletion.
START TRANSACTION;
UPDATE reservations
SET state=CASE
        WHEN @outcome='deleted' THEN 'revoked'
        WHEN @outcome='unique' AND proposed_uuid=@observed_uuid
             AND team_id=@observed_team AND @observed_id > 0
             AND (host_id IS NULL OR host_id=@observed_id) THEN 'active'
        ELSE 'quarantined'
    END,
    host_id=IF(state='active', @observed_id, host_id),
    generation=generation + (state IN ('revoked','quarantined'))
WHERE operation_id=@operation AND fingerprint=@fingerprint
  AND generation=@generation AND state IN ('reserved','active')
  AND @outcome IN ('unique','ambiguous','deleted');

INSERT INTO outbox(event_id, operation_id, generation)
SELECT operation_id, operation_id, generation FROM reservations
WHERE operation_id=@operation AND fingerprint=@fingerprint
  AND generation=@generation AND state='active' AND @outcome='unique'
  AND proposed_uuid=@observed_uuid AND team_id=@observed_team AND host_id=@observed_id
ON DUPLICATE KEY UPDATE event_id=outbox.event_id;
COMMIT;
