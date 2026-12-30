# CMR Reindexer Application

Reindexes concepts from the metadata database into Elasticsearch. It uses the indexer's code in its own process and writes in bulk, so it puts no load on the indexer app or its queues.

Each request that starts a run creates a job. A job saves its cursor as it goes, so it can be paused, resumed, or taken over by another task (instance of the app).

## Starting a run

Every endpoint that starts or changes something needs a token with system-level `INGEST_MANAGEMENT_ACL` update permission, in the `Authorization` or `Echo-Token` header.

| Method | Path | Reindexes |
|--------|------|-----------|
| POST | `/reindex/granules` | The granules of all providers |
| POST | `/reindex/granules/providers` | The granules of the providers in the body |
| POST | `/reindex/granules/provider/{provider-id}` | The granules of one provider |
| POST | `/reindex/granules/collection/{concept-id}` | The granules of one collection |
| POST | `/reindex/{concept-type}` | All concepts of a type |
| POST | `/reindex/concept/{concept-id}` | One concept, before the response is sent |

The concept types are `collections`, `variables`, `services`, `tools`, `subscriptions`, `generics`, `data-quality-summaries`, `order-options`, `visualizations`, `grids` and `citations`. `order-options`, `visualizations` and `citations` include the drafts of those types. A generic type that isn't in `CMR_APPROVED_PIPELINE_DOCUMENTS` gets a 404.

    curl -i -XPOST -H "Authorization: XXXX" http://localhost:3005/reindex/granules/provider/PROV1

    curl -i -XPOST -H "Authorization: XXXX" -H "Content-Type: application/json" \
        -d '{"provider_ids": ["PROV1", "PROV2"]}' \
        http://localhost:3005/reindex/granules/providers

The bulk endpoints return a 202. `/reindex/concept/{concept-id}` returns a 200, because it indexes the concept first. The body has the job's id:

```json
{"job_id": "2e231bdb-d899-46eb-bb34-f35a552b918d", "message": "Reindex started for provider PROV1"}
```

A run gets a 409 when another running job still has to reindex the same provider, collection or concept type. The message names that job. Other overlaps aren't detected: a provider's run and a run of one of its collections can run at the same time, and so can `generics` and `grids`.

Granules of small providers share a table that can't be scanned efficiently by provider. `/reindex/granules` skips those providers, and the other bulk granule endpoints return a 400 for them.

### Dates

The bulk granule endpoints take the parameters `after` and `before`, in the format `YYYY-MM-DDTHH:MM:SSZ`. A run finds the granules that have a revision in that range and indexes the latest revision of each.

* `before` defaults to the time of the request. Later changes are left to normal indexing.
* `after` can't be more than 30 days ago, unless the header `X-CMR-Override-Date-Limit: true` is sent.

### Deleted granules

A run also removes granules from the index that were deleted in the database, and writes the documents that the deleted granules search uses.

### Changes during a run

A run doesn't replace a document made from a newer revision. Some changes don't create a revision, such as a new association of a generic concept. If one is made while a run is indexing that concept, it can be missing from the index until the concept is indexed again.

### What a run doesn't touch

* The indexes of all revisions
* Documents of concepts other than granules that were deleted in the database
* The deleted granules document of a granule that was ingested again

## Jobs

| Method | Path | Description |
|--------|------|-------------|
| GET | `/jobs` | Lists jobs, in no particular order. Optional parameters: `status`, and `limit` (1 to 200, 50 by default). |
| GET | `/jobs/{job-id}` | Returns one job |
| POST | `/jobs/{job-id}/pause` | Stops a running job until it is resumed |
| POST | `/jobs/{job-id}/resume` | Continues a paused or failed job from where it stopped |
| DELETE | `/jobs/{job-id}` | Cancels a running or paused job. It can't be resumed. |

A pause or cancel usually takes effect within a few seconds, but can take minutes during a slow query (common with `after`) or a batch of large collections. A resumed job continues from its last saved cursor and repeats at most one page of concepts, or one window of row ids in a provider run. Resuming gets a 409 if another running job covers the same work.

| Status | Meaning |
|--------|---------|
| `running` | Being worked on, or waiting for green Elasticsearch, the rate limit or a free scan slot |
| `paused` | Stopped until it is resumed |
| `completed` | All concepts were processed. Check `total_failed`. |
| `failed` | Gave up after about an hour of retries without progress. See `last_error` and the log. |
| `cancelled` | Stopped for good |

The most useful fields of a job:

| Field | Meaning |
|-------|---------|
| `total_dispatched` | Concepts loaded, including those in `total_failed` and `total_conflicts`. Provider runs can count a granule more than once when its revisions are far apart in the table. |
| `total_failed` | Documents that couldn't be built or that Elasticsearch rejected. The log has the reasons. |
| `total_conflicts` | Documents left alone because the concept has a newer revision |
| `scan_provider`, `scan_cursor` | Where the job continues: a row id in provider runs, otherwise a concept id |
| `providers_done`, `providers_remaining` | Progress of runs that go through providers |
| `progressed_at` | When the job last saved its cursor. If that was long ago and Elasticsearch is green, pause and resume the job. |
| `avg_dispatch_rate_per_minute` | Leaves out the time the job was paused or failed |
| `last_error` | The job's last error. It is kept if the job recovers, and cleared by a resume. |
| `last_heartbeat`, `heartbeat_age_seconds` | When the job's task last renewed its lease |
| `lease_lapsed` | `true` when the job's task stopped renewing its lease. Another task takes it over. |

Jobs are deleted 30 days after they end or are paused.

## Rate limit

`GET /throttle` returns the maximum number of concepts the task indexes per minute, over all its jobs. `PUT /throttle` changes it, for running jobs too:

    curl -i -XPUT -H "Authorization: XXXX" -H "Content-Type: application/json" \
        -d '{"rate_per_minute": 50000}' http://localhost:3005/throttle

This only changes the task that answers, until it restarts. Set `CMR_REINDEXER_RATE_PER_MINUTE` to change it for good.

## Health and status

* `GET /health` reports only that the app is up. The load balancer uses it, and an outage elsewhere must not end a running job.
* `GET /status` returns the jobs and rate limit of the task that answers, and the health of both Elasticsearch clusters.

## How jobs survive problems

* **Elasticsearch isn't green:** all jobs wait until both clusters are.
* **The database, Elasticsearch, Redis or another CMR app it needs fails:** the job continues from its cursor after a short wait. After 120 failures in a row, which takes about an hour, it is marked as failed and can be resumed.
* **The task is stopped, as in a deployment:** it hands its jobs over, and another task usually continues them within a minute. If a job doesn't stop in time, it is taken over once its lease lapses.
* **The task dies:** another task takes its jobs over once their lease lapses. If a job crashes every task that runs it, pause or cancel it.

Each running job belongs to one worker, recorded in `owner`. Its updates only succeed while it is the owner, so a job never has two workers making progress.

A task runs up to five granule jobs at a time, and the others wait. Jobs of other concept types aren't limited.

## Configuration

| Variable | Default | Description |
|----------|---------|-------------|
| `CMR_REINDEXER_JOB_TABLE` | `cmr-reindexer-jobs` | DynamoDB table of the jobs. Its hash key is the string `job_id`, and its TTL attribute is `ttl`. |
| `CMR_REINDEXER_RATE_PER_MINUTE` | 200000 | Maximum number of concepts a task indexes per minute |
| `CMR_REINDEXER_INDEX_BATCH_SIZE` | 500 | Concepts loaded and written at a time |
| `CMR_MAX_BULK_OPERATIONS_PER_REQUEST` | 500 | Documents in each bulk request. Much slower when it is far below the batch size. |
| `CMR_REDIS_POOL_MAX_WAIT_MS` | 3000 | Milliseconds to wait for a Redis connection. Without a limit (-1), a job can hang after a Redis outage. |
| `CMR_DB_CONNECTION_WAIT_TIMEOUT` | 30 | Seconds to wait for a database connection before the job retries |
| `CMR_COLLECTION_LARGE_FILE_PROVIDERS_REINDEX_BATCH_SIZE` | 20 | Collections of `GHRSSTCWIC` and `NOAA_NCEI` indexed at a time |
| `CMR_REINDEXER_ID_RANGE_CHUNK_SIZE` | 20000 | Row ids in each window of a provider run |
| `CMR_REINDEXER_PAGE_SIZE` | 1000 | Rows in each page of the other runs |
| `CMR_REINDEXER_LEASE_MINUTES` | 5 | How long a running job can go without renewing its lease before another task takes it over |
| `CMR_REINDEXER_DYNAMODB_ENDPOINT` | | URL of a local DynamoDB |
| `CMR_REINDEXER_ALLOW_YELLOW_ELASTIC` | false | Index while a cluster is yellow. A cluster with a single node always is. |

The four settings without `REINDEXER` in their name are shared with other apps, which have different defaults. dev-system uses those too.

It also needs the indexer's settings for Elasticsearch, Redis and the other CMR apps, and metadata-db's for the database. Settings that shape documents, such as `CMR_APPROVED_PIPELINE_DOCUMENTS`, `CMR_ONGOING_DAYS` and `CMR_OPENSEARCH_CONSORTIUMS`, must have the same values as in the indexer.

dev-system starts the app when its database is external: `CMR_DEV_SYSTEM_DB_TYPE=external`, or `(reset :db :external)` in the REPL. In dev-system it keeps the jobs in memory and also indexes while a cluster is yellow.

***

## License

Copyright © 2026 NASA
