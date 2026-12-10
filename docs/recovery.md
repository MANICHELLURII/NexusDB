# NexusDB recovery runbook

Use an ADMIN bearer token for operator endpoints under `/internal/admin/storage` and `/actuator/reconciliation`. Keep node addresses and commands private. Record the database identity, topology generation, and relevant job IDs before taking action.

## Node failure, corruption, and interrupted writes

- For a node outage, inspect topology health and the affected hash's operator replica list. Keep the original node ID and reattach its volume when restarting it. A read can succeed through a different valid replica. The coordinator can restore redundancy on another reachable active node, and the preferred node might receive a new verified copy when it returns.
- For corruption, preserve evidence before repair when investigation requires it. A read can mark a copy CORRUPT or MISSING while returning healthy bytes from another node. Run reconciliation to check the remaining inventory. The repair worker can recover the damaged location using verified source bytes. If all copies are bad or unavailable, restore from a trusted matching backup and verify the digest before resuming traffic.
- After an interrupted upload, read the object head and check the original ETag before retrying. A failed request can have left verified replica files and catalog entries. The relational transaction either advances the head and stores the version together or rolls back. Physical orphans remain candidates for collection.
- After restart, durable migration jobs remain inspectable and can be run again. A running repair is claimable after its lease expires. Review `GET /internal/admin/storage/repairs` for failed jobs. Address the underlying node or network condition, then use `POST /internal/admin/storage/repairs/{id}/retry`. A topology change supersedes old-generation work and discovery creates current work.
- PostgreSQL unavailability stops authoritative reads, writes, repair publication, and garbage collection. Redis degradation does not replace the metadata database. On coordinator restart, the storage-root binding and database policy are rechecked. Neither a replica nor a node health endpoint can take over PostgreSQL or the coordinator.

## Safe garbage collection

1. Review a dry run using `POST /internal/admin/storage/gc`. The default grace period is one day and covers both the file timestamp and time since first observation. Dry runs persist marks for later revalidation.
2. Stop all normal coordinators and allow in-flight work to settle. Use a fresh control session after stopping peers. Keep every storage node registered and preserve the same volume mappings.
3. Set `NEXUS_STORAGE_MAINTENANCE=true`. Recreate the coordinator and all storage nodes. The coordinator persists the maintenance barrier and the nodes refuse writes. Do not clear this flag, bypass the protocol, or start another maintenance deployment while a sweep is active.
4. Request `POST /internal/admin/storage/gc?dryRun=false` in bounded batches. Inspect the reclaimed bytes and failures. Failed deletes stay eligible for retry when the node is back. Check the append-only `gc_audit` table for candidate outcomes. Never manually delete authoritative or potentially live payloads.
5. Run reconciliation and verify representative historical content. Call `POST /internal/admin/storage/maintenance/end` from the maintenance coordinator. Stop it, clear the environment flag, and recreate the normal coordinator and nodes. Recheck readiness before opening traffic.

An offline or retired node is outside a successful sweep. Keep a retiring node registered and reachable in maintenance if its obsolete files should be collected. If a maintenance process dies, keep normal traffic stopped and restart maintenance using the same database and volumes. Do not clear persistent maintenance by directly editing tables while a sweep could still be running.

## Coordinated backup and restore

Quiesce public writers, topology edits, repair and collection. Record the topology and take a database backup plus backups of every registered node volume from the same quiescent interval. Preserve the coordinator authority marker and PostgreSQL store identity. Include any retained volume used as a recovery source. Redis cache and rate state are disposable, and restoring an older database snapshot requires clearing the matching Redis namespace and restarting the coordinator.

On restore, mount the matched volumes and start in isolation. Confirm the database policy, verify every reachable node identity, run reconciliation, and verify downloads of historical versions before accepting writes. Rerun pending migration and repair jobs after checking the reports. Backup success depends on recovering the database and sufficient verified payload replicas. Node redundancy provides storage availability and does not eliminate the coordinator or PostgreSQL as failure domains.

## Run a backup and fresh restore

The Python 3.9+ utility uses Docker Compose with separate authority and payload volumes. It assumes one dedicated project controls those volumes. Stop other coordinators and node processes with access to them before starting. The script stops the source writers, checks that the database is outside persisted maintenance, records a PostgreSQL dump and tar files, and writes SHA-256 checksums. Mount a destination with enough space and restrict access because the bundle contains user metadata and payloads.

```powershell
python ops/backup_restore.py backup --project nexusdb --bundle D:\private-backups\nexusdb-2026-12-09
python ops/backup_restore.py restore --project nexusdb-restored --bundle D:\private-backups\nexusdb-2026-12-09
docker compose -p nexusdb-restored up -d --wait
```

Set a separate loopback port if the source must run at the same time. Use the identical Compose topology and storage policy. Pass `--expansion` to both commands for the registered fourth node. Validate hashes for multiple retained versions in the restored deployment. The source payload services stay stopped after the backup. A failed restore can leave partial volumes. Recover into another fresh project and preserve the backup unchanged.
