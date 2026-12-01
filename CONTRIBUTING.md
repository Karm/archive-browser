# Contributing

## Design goals for humans and machines alike

A read-only, static archive browser for CI artifacts, built for speed and scale
(tens of thousands of job directories) with as few moving parts as possible:

- **No web-side writes.** The web tier is read-only - no edit actions, no forms,
  no POST/PUT/DELETE, no login page, no "backoffice". Content changes only through rsync uploads + SSG (the static site generator in this repo).
- **Pre-generated, not dynamic.** A native static-site generator (SSG) renders
  JUnit reports and build pages to static HTML/JSON; nginx just serves files.
- **No JS framework.** The frontend is vanilla HTML/JS. No build step, no
  dependencies, no npm, no jquery, no jchart, no chartsjs, no threejs. Keep it that way.
- **nginx does no writes.** No rewrites-as-logic, no writes to /jobs; just
  static serving, `autoindex`, and `sub_filter` branding of directory listings. The user `nginx` can only `rx` the `/jobs`, keep it that way.

Before adding a dependency, a dynamic feature, or a write path, reconsider.
Before adding calls to external services, APIs etc., watch [KRAZAM](https://www.youtube.com/watch?v=y8OnoxKotPQ) and reconsider.

## How it's wired

```
Jenkins ──rsync(rrsync, /jobs only)──▶ /jobs/<job>/builds/<id>/{test-results,archive,log,.done}
                                              │
                        SSG (Quarkus native) watches for .done
                                              │
                      renders report.json / trend.json / index pages
                                              │
                         nginx serves /jobs and /var/www/html (read-only)
```

- **ssg/** - Quarkus app, compiled to a native binary (`ssg.service`), runs as
  the unprivileged `example_user` user.
- **webui/** - vanilla frontend: `index.html` (landing), `app.html`/`app.js`
  (JUnit job page), `style.css`, `favicon.svg`.
- **ansible/** - one `playbook.yml` + templates; deployment is feature-flag driven.
- **Makefile** - build/deploy/test entry points.

## SSG processing pipeline

1. Uploader sends the build tree, then `.done` **last** (separate rsync).
2. SSG's scheduler scans `/jobs/**/.done` (`SSG_WATCH_CRON`).
3. Each `.done` is atomically renamed to `.processing` (acts as a lock); a worker
   pool processes the build.
4. An immutable `.processed` (epoch-ms) is created once - builds are ordered by it
   (newest first), so order survives reprocessing/redeploys.
5. `report.json` + `trend.json` (or the build-job page) are generated; `.processing`
   is deleted. A stale `.processing` (>30 min) is reverted to `.done` by a reaper.

Job type is detected from content: any `.xml` under `test-results/` (or `TEST-*.xml`
under `archive/`) -> JUnit job; else `archive/`/`log` -> build-artifact job.
JTREG type of job is planned, but not yet implemented.

## nginx / security notes

- Read-only: `limit_except GET HEAD OPTIONS { deny all; }`.
- `disable_symlinks if_not_owner`; sentinel files (`.done`/`.processing`/`.processed`) denied.
- `sendfile` + `open_file_cache` for serving; `autoindex_format json` powers the JS listings.
- Uploads: `rrsync`-restricted to `/jobs/` (no shell, no traversal); nginx runs
  unprivileged; ACLs let the nginx group read `/jobs/`.

## Build

```bash
make build-ssg GRAALVM_HOME=/path/to/mandrel JAVA_HOME=/path/to/jdk   # native binary
make build-docs                                                       # docs/*.md -> *.html
```

## Test

```bash
./lint.sh    # fast, no container: ansible syntax + rendered nginx/sshd config checks
make test    # end-to-end in CentOS Stream containers (needs podman); builds the binary first
```

`test.sh` deploys the one playbook into two feature configurations - dev/HTTP
(Stream 10) and full/HTTPS (Stream 9) - and asserts the result (nginx serves,
ACLs, SSG output format, TLS + headers + redirect, upload sshd, fail2ban, rrsync).

## Local dev instance

```bash
./play-locally.sh [playtest-jobs-dir]     # builds + runs a container on http://localhost:8090
./mark-all-done.sh <dir> fileserver-playtest   # re-touch .done everywhere and watch SSG reprocess
```

The container scans every 5 s and mounts the jobs dir, so edits are picked up fast.

See **[DEPLOYMENT.md](DEPLOYMENT.md)** for deploying to a server and
**[docs/General HOW-TO.md](docs/General%20HOW-TO.md)** for the uploader/Jenkins side.

## LLM policy

Use whatever you want, but personally read, understand and test every line. Thanks.
