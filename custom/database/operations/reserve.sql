INSERT INTO reservations(operation_id, fingerprint, proposed_uuid, team_id)
VALUES (@operation, @fingerprint, @uuid, @team)
ON DUPLICATE KEY UPDATE operation_id=operation_id;

SELECT COUNT(*) FROM reservations
WHERE operation_id=@operation AND fingerprint=@fingerprint
  AND proposed_uuid=@uuid AND team_id=@team AND state IN ('reserved','active');
