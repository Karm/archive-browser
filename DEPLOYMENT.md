# Deployment

One Ansible playbook, driven by Makefile variables. The same `make deploy`
covers everything from a local HTTP box to a public HTTPS server - features are
just flags, not separate playbooks. It's Fedora/RHEL/CentOS oriented, other distros might need tweaks.

## Feature flags

| Variable | Default | Effect |
|---|---|---|
| `DEPLOY_HOST` | - | Target host (required) |
| `DEPLOY_USER` | `root` | SSH user; if not `root`, Ansible escalates with `su -` and prompts for the root password |
| `SSH_KEY` | `~/.ssh/id_rsa` | Deployment key |
| `PROXY_JUMP` | - | SSH jump host |
| `JENKINS_PUBKEY` | - | Public key to install `rrsync`-restricted for uploads |
| `NGINX_TLS_DOMAIN` | (empty) | Set -> HTTPS (TLS 1.3, HSTS, HTTP->HTTPS redirect). Empty -> HTTP only |
| `UPLOAD_SSH_PORT` | `22` | Non-`22` -> a separate, hardened upload-only sshd on that port |
| `ENABLE_FAIL2BAN` | `false` | Install + configure fail2ban (pulls EPEL) |
| `ENABLE_SELINUX_PORT` | `false` | Label the upload SSH port `ssh_port_t` (needed when `UPLOAD_SSH_PORT != 22`) |
| `RSYNC_USER` | `example_user` | Upload account |
| `CONTACT_EMAIL`, `DEPLOY_SUBTITLE` | defaults | Landing-page branding |
| `GRAALVM_HOME`, `JAVA_HOME` | Makefile defaults | Toolchain for the native build |
| `SSG_WATCH_CRON` | `0/30 * * * * ?` | How often SSG scans `/jobs` for `.done` (Quartz cron; default every 30 s) |
| `SSG_REAPER_CRON` | `0 0/30 * * * ?` | How often SSG reclaims stale `.processing` files (Quartz cron; default every 30 min) |
| `SSG_REAPER_AGE_MINUTES` | `30` | Age after which a `.processing` file is reverted to `.done` |
| `SSG_WORKER_POOL_SIZE` | `10` | SSG parallel build-processing threads |
| `FAIL2BAN_MAXRETRY` | `3` | Failed attempts before a ban (only with `ENABLE_FAIL2BAN`) |
| `FAIL2BAN_BANTIME` | `3600` | Ban duration, seconds (only with `ENABLE_FAIL2BAN`) |
| `FAIL2BAN_FINDTIME` | `600` | Window for counting failures, seconds (only with `ENABLE_FAIL2BAN`) |

SSG tuning is baked into the `ssg.service` systemd unit at deploy time (no rebuild,
no editing files on the host). All of the above are plain `make deploy VAR=value`.

The host firewall is **not** managed here - open 80/443 and the upload SSH port
at the cloud-provider level.

If you use `ENABLE_FAIL2BAN` and experience issues from your uploaders, check if they are not banned.

## Examples

Internal, HTTP, uploads over the main sshd:

```bash
make deploy DEPLOY_HOST=192.168.1.100 JENKINS_PUBKEY=~/.ssh/jenkins.pub
```

Public, HTTPS, separate hardened upload sshd + fail2ban, non-root admin via jump host:

```bash
make deploy \
  DEPLOY_HOST=archive.example.com DEPLOY_USER=admin PROXY_JUMP=jump.example.com \
  NGINX_TLS_DOMAIN=archive.example.com UPLOAD_SSH_PORT=42424 \
  ENABLE_FAIL2BAN=true ENABLE_SELINUX_PORT=true \
  JENKINS_PUBKEY=~/.ssh/jenkins.pub \
  DEPLOY_SUBTITLE='Public build archive'
```

## What gets deployed

- **nginx** - read-only static serving of `/jobs` + `/var/www/html`; with
  `NGINX_TLS_DOMAIN`: TLS 1.3, security headers (HSTS, CSP, X-Frame-Options,
  nosniff, Referrer-Policy), and an HTTP->HTTPS redirect (ACME path excepted).
- **SSG** (`ssg.service`) - native binary processing `/jobs`, runs as `RSYNC_USER`.
- **Upload SSH** - the `JENKINS_PUBKEY` installed with a forced
  `rrsync /jobs/` command (no shell, no traversal). With `UPLOAD_SSH_PORT != 22`
  this is a dedicated, locked-down sshd (no root, no passwords, no forwarding/PTY,
  only `RSYNC_USER`); fail2ban and SELinux labeling apply when enabled.

## TLS

With `NGINX_TLS_DOMAIN`, certs must already exist at
`/etc/letsencrypt/live/<domain>/{fullchain,privkey}.pem` (the deploy fails otherwise).
Obtain them once on the server:

```bash
certbot certonly --webroot -w /var/www/html -d <domain> --staging   # dry run first
certbot certonly --webroot -w /var/www/html -d <domain>             # then for real
```

`certbot renew` auto-renews via its timer; nginx reloads pick up new certs.

## Verify

```bash
systemctl status nginx ssg sshd-upload      # services (sshd-upload only if separate ssh port used)
journalctl -u ssg -f                        # processing
curl -I https://<domain>                    # HTTPS 200 / HTTP 301 redirect
fail2ban-client status sshd-upload          # if enabled
```

Test a real upload (uploads are rsync-only, destination is exactly `:.`):

```bash
mkdir -p t/test-job/builds/1/archive && echo hi > t/test-job/builds/1/archive/f.txt
rsync -rt -e "ssh -i <key> -p <port>" t/ example_user@<host>:.
mkdir -p d/test-job/builds/1 && touch d/test-job/builds/1/.done
rsync -rt -e "ssh -i <key> -p <port>" d/ example_user@<host>:.
```

See [docs/General HOW-TO.md](docs/General%20HOW-TO.md) for the full uploader/Jenkins side.

## Troubleshooting

- **TLS cert not found** -> run certbot (above), or omit `NGINX_TLS_DOMAIN` for HTTP.
- **`sudo: a password is required` / become fails** -> `DEPLOY_USER` is non-root;
  the playbook uses `su -` and prompts for the **root** password (enter it at `BECOME password:`).
- **sshd-upload won't start** -> `sshd -t -f /etc/ssh/sshd_upload.conf`; `journalctl -u sshd-upload`.
- **SELinux blocks the upload port** -> `semanage port -a -t ssh_port_t -p tcp <port>`
  (or deploy with `ENABLE_SELINUX_PORT=true`).
- **Upload errors** - `Not invoked via sshd` / `unsafe arg`: you used a remote
  command or a `./` destination. Only rsync to `:.` works.
