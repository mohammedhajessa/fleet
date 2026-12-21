package contracts

import (
	"encoding/json"
	"time"
)

// DPCInventory is the committed-on-acknowledgment view of an authenticated
// report. Omitted sections are retained; credentials are never forwarded.
type DPCInventory struct {
	Host                                    Host
	Mode                                    string
	SeenAt                                  time.Time
	Hardware, OS, Apps                      json.RawMessage
	HardwareChanged, OSChanged, AppsChanged bool
}
