"""CLI helpers for managing CellCon chunked cloud backups."""

from __future__ import annotations

import argparse
import json
import sys

from .backup import ChunkBackupManager
from .config import ServerConfig
from .db import CellConDB


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="CellCon server backup CLI")
    sub = parser.add_subparsers(dest="command", required=True)

    sub.add_parser("backup-all", help="Create & upload new backup chunks for all accounts")

    p_list = sub.add_parser("list-chunks", help="List backup chunks for an account username")
    p_list.add_argument("username")

    p_verify = sub.add_parser("verify", help="Verify backup chunk integrity for an account username")
    p_verify.add_argument("username")

    p_restore = sub.add_parser("restore", help="Restore backup chunks for an account username")
    p_restore.add_argument("username")

    p_rebuild = sub.add_parser("rebuild-index", help="Rebuild backup chunk index from cloud manifests")
    p_rebuild.add_argument("username")

    p_bare = sub.add_parser(
        "restore-account-id",
        help="Bare-metal restore of an account + manifests + records from cloud storage into an empty DB",
    )
    p_bare.add_argument("account_id")

    args = parser.parse_args(argv)
    config = ServerConfig.from_env()
    db = CellConDB(config.db_path)
    mgr = ChunkBackupManager(db, config)
    try:
        if args.command == "backup-all":
            print(json.dumps(mgr.backup_all_accounts(), indent=2))
            return 0
        if args.command == "restore-account-id":
            print(json.dumps(mgr.restore_bare_metal_account(args.account_id), indent=2))
            return 0
        acct = db.get_account_by_username(args.username.strip().lower())
        if not acct:
            print(f"Account not found: {args.username}", file=sys.stderr)
            return 1
        if args.command == "list-chunks":
            print(json.dumps(db.list_backup_chunks(acct["account_id"]), indent=2))
        elif args.command == "verify":
            res = mgr.verify_account(acct["account_id"])
            print(json.dumps(res, indent=2))
            return 0 if res["ok"] else 2
        elif args.command == "restore":
            print(json.dumps(mgr.restore_account(acct["account_id"]), indent=2))
        elif args.command == "rebuild-index":
            print(json.dumps(mgr.rebuild_index_from_store(acct["account_id"]), indent=2))
        return 0
    finally:
        db.close()


if __name__ == "__main__":
    raise SystemExit(main())
