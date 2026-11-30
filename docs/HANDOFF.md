# Handoff

**Status (2026-11-30 15:00 IST):** Initiative 1 is done. Initiative 2, Phase 1 is done. **Initiative 2, Phase 2
(schema design on ScyllaDB) is IN PROGRESS: steps 1-4 are committed, and steps 5-6 are next.** The user said "go" for
Phase 2, so continue without asking. Stop when Phase 2 is finished (the CLAUDE.md phase-end rules).

**Goal.** Build the Promotions Platform from `docs/PLAN.md` step by step, at production quality, so the user can
explain and defend every part. The order is Initiative 1 (done), then 2 (in progress), then 3a, then 4. Ask before
the stretch modules 3b and 3c.

**Where things live.** Scope: `docs/PLAN.md`. Rules: `CLAUDE.md`. Learning record: `docs/HANDBOOK.md`; the
Initiative 2 sections come after the "Initiative 1 completion audit" and before the Glossary. Raw data: `docs/data/`,
where Initiative 2 files are named `i2-phase-<n>-...`.

**Phase 2 commits so far** (`git log --oneline 11118d7^..HEAD`):
- 11118d7: ScyllaDB in Compose (profile `scylla`, image 2026.3.6, cores 5-6, `--smp 2 --memory 1536M
  --reserve-memory 256M --max-networking-io-control-blocks 1000 --developer-mode 1`); the driver
  `com.scylladb:java-driver-core` 4.19.4.0; `CqlMigrator`/`CqlMigration` (Flyway's rules for CQL: checksums,
  `schema_history`, idempotent statements only); `cql/V1__entitlements.cql`; the `scylla-migrate` command.
- fa8361a: `ScyllaEntitlementStore` (every write `USING TIMESTAMP = version`, so the highest version wins without
  a read or an LWT) and `entitlement/EntitlementRow`; `ScyllaEntitlementStoreIT` (7 tests, including the two hazards);
  `TestScylla.shared()` (one container per JVM).
- f9ce5d9: `ConsistencyExperiment` on 3 nodes. Data: `docs/data/i2-phase-2-consistency-2026-11-30.txt`.
- 93bc130: `TombstoneExperiment`. Data: `docs/data/i2-phase-2-tombstones-2026-11-30.txt`.
- Errors and wrong assumptions are already logged verbatim under the Phase 2 `> WORK IN PROGRESS` marker in the
  HANDBOOK: the Seastar memory reserve, the AIO limit (`aio-max-nr` 65,536 is VM-wide), the `--help-seastar` hang,
  the store mutation check (5 of 7 tests fail without `USING TIMESTAMP`), the tombstone test that expected a
  resurrection, and its unconditional RESULT text.

**Decisions taken (write them into the Phase 2 decisions table):**
- **Consistency: `LOCAL_QUORUM` for reads AND writes** (the `spring.cassandra.request.consistency` default).
  - Why:
    - R + W > RF, so a read sees the latest acknowledged write. The experiment proved that `ONE` returns stale data
      (v1 after v2) and that `QUORUM` returns v2 and repairs.
    - Quorum survives 1 of 3 nodes down.
    - A stale "first-order eligible" costs money.
    - The parity checker (Phase 5) must not see false mismatches.
    - Redis absorbs most reads, which hides the extra read latency.
    - `LOCAL_` keeps the request in one datacenter.
    - A write at `ONE` can be lost if that one replica dies before the write spreads.
  - Rejected:
    - `ONE` for reads: stale, as shown.
    - `ALL`: one down node fails every request.
    - `QUORUM` across datacenters: pays cross-datacenter latency.
  - Measured: the failure detector took about 23.3 s to mark a frozen node down (3 runs). Before that, requests to it
    time out instead of failing fast.
  - The latency difference between `ONE` and `QUORUM` was NOT measured (all replicas share one laptop): `[TBD]`.
- **Tombstones and TTL:**
  - discount-service never deletes an entitlement and never sets a TTL on one, so there is nothing to migrate.
  - No TTL on this table ever: an expiry would silently turn a buyer back into "first-order eligible".
  - If a delete path is added later (for example account erasure), it must:
    - be `DELETE ... USING TIMESTAMP` greater than or equal to the deleting event's version;
    - be dual-written;
    - leave `gc_grace_seconds` (default 864,000 s) longer than the backfill plus repair window, otherwise a late
      older copy resurrects the row.
  - Repair must run at least once per `gc_grace_seconds`.
  - ScyllaDB adds `propagation_delay_in_seconds = 3600` by default, and a tombstone survived compaction even with
    grace 0 (cause `[UNVERIFIED]`).
  - Phase 1 showed PostgreSQL's MVCC counterpart: dead tuples and bloat.
- **Schema:** partition key `user_id` only, about 64 B per partition; LeveledCompactionStrategy (read-heavy and
  overwrite-heavy); keyspace replication comes from configuration, RF 1 locally and 3 in production; the version is
  also stored as a column for parity.
- **Why not an LWT** (`IF version < ?`): Paxos with about 4 round trips, and an absent row needs a separate
  `INSERT IF NOT EXISTS`. Step 5 should measure the LWT upsert against the timestamped upsert.
- **Inputs for Phase 4, add to the HANDBOOK open issues:**
  - the Scylla `upsert` cannot report whether it won;
  - every writer must use `USING TIMESTAMP = version`;
  - same version must mean same content;
  - the backfill must also write `USING TIMESTAMP = version`, which is what makes backfill and dual write commute.

**Next: step 5, the proof-of-concept benchmark** (the plan's "How the team understands it": compare candidates on
latency, throughput, cost and operational burden, then a decision document).
- Candidates:
  - PostgreSQL 16, the incumbent: the existing `infra-postgres-1`, which already holds 5,000,000 `usr-*` rows plus
    599,962 `lt-*` rows.
  - Cassandra 5.0.9 (image pulled).
  - ScyllaDB 2026.3.6 (image pulled).
  - Optionally a ScyllaDB LWT-upsert variant.
- Fairness:
  - the same cores for every store, one store at a time;
  - the same memory limit;
  - the same data: load the 5,000,000-user `SyntheticPopulation` (seed 20261130, as-of 2026-11-30T00:00:00Z) into
    each CQL store with the V1 table, writing `USING TIMESTAMP = version`;
  - a plain benchmark loader, not the Phase 3 backfill.
- Workload:
  - the open model at fixed rates, with Zipf s = 1.0 keys mapped through `SyntheticPopulation.userId(rank)`;
  - read share 95%, an assumption to state as such;
  - latency measured from the intended start (coordinated omission);
  - HdrHistogram (`org.hdrhistogram:HdrHistogram` 2.2.2 exists on Maven Central; justify the dependency);
  - report p50, p99, p99.9, errors, CPU from `docker stats`, and disk bytes per row;
  - note that the client runs on the host through Docker Desktop's port proxy, unless it is containerised.
- Cassandra memory: set `MAX_HEAP_SIZE`/`HEAP_NEWSIZE` to about 1 GB.
- Watch the 16 GB RAM: stop Cassandra before starting the next store.
- Write the results to `docs/data/i2-phase-2-poc-benchmark-<date>.*` and a decision table in the HANDBOOK.

**Step 6: finish Phase 2.**
- Write the full HANDBOOK section with the fixed subheadings. Move the WIP log lines into their sections.
- Glossary: consistency level, quorum, R + W > RF, tombstone, gc_grace_seconds, LWT/Paxos, write timestamp
  (last-write-wins), shard (Seastar), partition key, compaction strategy (STCS/LCS), hinted handoff, read repair,
  failure detector.
- Update the Start here status table and add the `scylla-migrate` run command.
- Run `mvn -B clean verify` from the root (the last full run was 2026-11-30 14:22 at fdd1cde; migration-toolkit then
  passed 21 unit + 22 integration tests at fa8361a). Check the coverage floor (94% lines / 95% branches).
  `ScyllaMigrateCommand` has no test yet.
- Then STOP and report in 3-5 lines.

**Local stack:** `infra-*` containers postgres, redis, kafka, prometheus, grafana and scylla (Compose profile
`scylla`; keyspace `discount` with V1 applied, empty table) are running. Never `down -v` without asking. The user's
uncommitted `.vscode/settings.json` change is theirs; leave it alone.

**Run and test.**
```
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
mvn -B clean verify          # log to a file and grep it
python3 -m unittest discover -s discount-service/analysis -v
# experiments (from migration-toolkit/): mvn -B verify -Dtest=NONE -Dsurefire.failIfNoSpecifiedTests=false -Dit.test=<Name> -Djacoco.skip=true
```
