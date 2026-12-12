// Validation-only hook. The composer installs this file in a temporary Fleet export.
package main

import (
	"context"
	"database/sql"
	"fmt"
	"os"
	"time"

	"github.com/fleetdm/fleet/v4/server/fleetcustom/app"
	"github.com/fleetdm/fleet/v4/server/fleetcustom/storage"
	"github.com/go-sql-driver/mysql"
)

func checkFoundation(ctx context.Context, core *sql.DB) error {
	ctx, cancel := context.WithTimeout(ctx, 5*time.Second)
	defer cancel()
	owners := storage.Ownership{
		Core:   storage.Pool{Schema: "fleet_core", RuntimeUser: "core_app", MigrationUser: "core_ddl", Journal: "goose", MaxOpen: core.Stats().MaxOpenConnections},
		Custom: storage.Pool{Schema: "fleet_custom", RuntimeUser: "custom_app", MigrationUser: "custom_ddl", Journal: "platform", MaxOpen: 2},
	}
	cfg := mysql.NewConfig()
	cfg.Net, cfg.Addr, cfg.DBName = "tcp", "mysql:3306", owners.Custom.Schema
	cfg.User, cfg.Passwd = owners.Custom.RuntimeUser, os.Getenv("FOUNDATION_TEST_PASSWORD")
	if cfg.Passwd == "" {
		return storage.ErrUnsafe
	}
	conn, err := mysql.NewConnector(cfg)
	if err != nil {
		return storage.ErrUnsafe
	}
	custom := sql.OpenDB(conn)
	defer custom.Close()
	custom.SetMaxOpenConns(owners.Custom.MaxOpen)
	if err := app.CheckStores(ctx, owners, core, custom); err != nil {
		return err
	}
	fmt.Fprintln(os.Stderr, "foundation: verified core and custom pool identities")
	return nil
}
