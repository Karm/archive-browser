# Archive Browser

A minimalist, read-only web archive for CI artifacts, JUnit test results. CI jobs push
results over restricted rsync; a static-site generator (ssg) renders JUnit reports and
build pages to static HTML/JSON with some JS; nginx serves them. No database, no web-side
writes, no JS framework. Built and tested to stay fast with tens of thousands of jobs.

Targets RHEL 10 and CentOS Stream 9/10. This repository includes rrsync, fail2ban, sshd settings. These are decent examples you absolutely must review. Do not blindly deploy what you find on GitHub.

## How it works

```
Your CI ──rsync (rrsync, /jobs only)──▶ /jobs/<job>/builds/<id>/...
                                              │  SSG (Quarkus native) on .done
                                              ▼
                        report.json / trend.json / static pages
                                              ▼
                        nginx (read-only static serving)
```

- **rsync ingestion** - uploads are `rrsync`-restricted to `/jobs/` (no shell).
- **SSG** - Quarkus native binary; watches `/jobs` for `.done` sentinels and
  pre-generates pages. Runs unprivileged as `example_user` (`ssg.service`).
- **nginx** - static serving, JSON autoindex, branded listings; strictly read-only.
- **Frontend** - vanilla HTML/JS, zero dependencies.

You must own and trust all your CI job uploaders as all are allowed to write to `/jobs`, so in theory one of your uploaders going rouge can overwrite the entire archive.

On the other hand, the web UI is on purpose read-only, can be opened to the Internet. There is no admin page, no login, no write actions whatsoever.

Be mindful of what your CI job uploaders upload so as you don't leak information about your CI infrastructure you didn't intend, e.g. compiler versions and git sha are likely fine, your hostnames or IP addresses are not. The read-only website allows users to browse and download everything uploaded.

## Repository layout

```
ansible/   Deployment (one feature-flag playbook + templates)
ssg/       Quarkus static-site generator (built into a native binary)
webui/     no-deps, no frameworks HTML/JS frontend
docs/      .md docs here are built into .html and served
Makefile   Build / deploy / test entry points
```

## Documentation

- **Integrate your CI/Jenkins jobs** (upload rules, `.done`/`.tested`, rrsync,
  JUnit/artifact/matrix examples): **[docs/General HOW-TO.md](docs/General%20HOW-TO.md)**
- **Deploy the server** (feature flags, HTTPS, upload sshd, fail2ban, TLS): **[DEPLOYMENT.md](DEPLOYMENT.md)**
- **Develop / architecture / testing**: **[CONTRIBUTING.md](CONTRIBUTING.md)**

## License

Apache 2.0 - see [LICENSE.md](LICENSE.md).

## LLM policy

Use whatever you want, but personally read, understand and test every line. Thanks.
