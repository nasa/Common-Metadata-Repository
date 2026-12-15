# cmr-oracle-lib

Contains utilities for connecting to and manipulating data in Oracle.

## Instructions for Obtaining Oracle Jars

Oracle Jars are not installed on public maven servers so they must be manually
obtained and installed.

### Configuring a Private Repository

If you have the jars located on a internal maven repository you can configure
the location of that through the environment variable `CMR_ORACLE_JAR_REPO`.
This will be used dynamically as the repository location in the leiningen
project.

### Manually installing the Oracle JDBC Jars

Download oracle Jars from Oracle's website. You can usually google for each of the jar files with a search term such as "ojdbc8.jar 19c download" to find the location of each jar file. In each case, be sure you get the version matching the versions specified in the `project.clj`. You need to download the following:

  * `ojdbc8.jar` - Orcale JDBC Driver
  * `ucp.jar` - Universal Connection Pool (not bundled with the JDBC driver)
  * `ons.jar` - Oracle Notification Services (should be on the same page as
    the JDBC driver)

To install the oracle jars for CMR:
1. `cd oracle-lib`
2. `mkdir support`
3. Put the Jars in `oracle-lib/support`
4. In the project root directory, run `cmr install oracle-libs` which will
   install the oracle jars in your local maven repository.

## Connection Dials

These settings control how many Oracle sessions CMR opens and how long requests
wait for one. They are read from environment variables when an app starts, so a
change takes effect on restart.

| Environment variable | Default | Controls |
|---|---|---|
| `CMR_DB_MAX_POOL_SIZE` | 100 | Most connections one pool opens. Must be at least 1; the app fails to start otherwise. |
| `CMR_DB_CONNECTION_WAIT_TIMEOUT` | 600 | Seconds one connection checkout waits on a full pool before it fails. It bounds each checkout, not the whole request. |
| `CMR_PARALLEL_CHUNK_SIZE` | 200 | Concepts per chunk when metadata-db fetches a batch of concepts; each chunk is read on one connection. 0 turns chunking off, so one connection reads the whole batch. |
| `CMR_PARALLEL_CHUNK_THREADS` | 2 | Most chunks one fetch reads at once, each on its own connection. |

The pool settings apply to every pool in a process: metadata-db, ingest and
search have one pool each (search embeds metadata-db), and bootstrap has two.
The chunk settings apply wherever metadata-db code fetches concepts: the
metadata-db app, search (for example umm_json results) and bootstrap.

### How they combine

- Sessions from one task: pools in the process × `CMR_DB_MAX_POOL_SIZE`.
- Sessions across CMR: add that up over every running task of every app. Keep
  the total below the database's session limit, with headroom for other
  clients.
- A fetch is split by provider and concept type, then into chunks of
  `CMR_PARALLEL_CHUNK_SIZE`, read at most `CMR_PARALLEL_CHUNK_THREADS` at a
  time. A page of 2000 granules from one provider with the defaults is 10
  chunks, 2 at a time, holding 2 connections.
- A task can run about `CMR_DB_MAX_POOL_SIZE` / `CMR_PARALLEL_CHUNK_THREADS`
  large fetches at once. Further fetches wait for connections. A fetch checks
  a connection out once per chunk, so under load a full pool slows requests
  rather than failing them.

### When to turn them

- Oracle near its session limit, or slowing under bursts: lower
  `CMR_DB_MAX_POOL_SIZE` on the apps with the most tasks, usually search. Extra
  requests then queue inside the app rather than open more sessions. Keep
  metadata-db's pool well above its concurrent saves: a save holds one
  connection while it borrows another, so a small pool there deadlocks until
  `CMR_DB_CONNECTION_WAIT_TIMEOUT` runs out.
- Oracle stalled with connections held for minutes: lower
  `CMR_DB_CONNECTION_WAIT_TIMEOUT` so waiting requests give up rather than hold
  threads and memory for up to 10 minutes. Under ordinary load it rarely
  triggers, because connections free up between chunks.
- Large pages slow while the database has spare capacity: raise
  `CMR_PARALLEL_CHUNK_THREADS`. Each step adds one connection per large fetch;
  10 runs every chunk of a 2000-concept fetch at once.
- `CMR_PARALLEL_CHUNK_SIZE`: smaller values mean more, shorter connection checkouts. Leave
  it at 200 unless measurements say otherwise.

## License

Copyright © 2014-2021 NASA
