#!/usr/bin/env bash
# Fast, container-free checks: playbook syntax + rendered config validity.
set -uo pipefail
cd "$(dirname "$0")"

fail=0
check(){ local d=$1; shift; printf '  %-40s' "$d"; if "$@" >/dev/null 2>&1; then echo OK; else echo FAIL; fail=1; fi; }
render(){ ansible localhost -m template -a "src=$1 dest=$2" -e "$3"; }

DOCS="docs_files=['General HOW-TO.md'] docs_links_html=<a>d</a> deploy_contact_email=a@b.c deploy_subtitle=x"
HTTP=/tmp/lint-http.conf HTTPS=/tmp/lint-https.conf SSHD=/tmp/lint-sshd.conf
trap 'rm -f "$HTTP" "$HTTPS" "$SSHD"' EXIT

echo "== lint =="
check "playbook syntax" ansible-playbook --syntax-check ansible/playbook.yml
render ansible/templates/nginx.conf.j2  "$HTTP"  "$DOCS" >/dev/null 2>&1
render ansible/templates/nginx.conf.j2  "$HTTPS" "enable_https=true nginx_tls_domain=t.local nginx_cert_file=/c/fc.pem nginx_key_file=/c/pk.pem $DOCS" >/dev/null 2>&1
render ansible/templates/sshd-upload.conf.j2 "$SSHD" "upload_ssh_port=42424 rsync_user=example_user" >/dev/null 2>&1

check "nginx (HTTP) renders"   test -s "$HTTP"
check "nginx (HTTPS) renders"  test -s "$HTTPS"
check "  TLS 1.3 only"         grep -q "ssl_protocols TLSv1.3" "$HTTPS"
check "  HSTS header"          grep -q "Strict-Transport-Security" "$HTTPS"
check "  HTTP->HTTPS redirect" grep -q "return 301 https" "$HTTPS"
check "  read-only guard"      grep -q "limit_except GET HEAD OPTIONS" "$HTTPS"
check "  symlink protection"   grep -q "disable_symlinks if_not_owner" "$HTTPS"
check "sshd-upload renders"    test -s "$SSHD"
check "  single upload user"   grep -q "AllowUsers example_user" "$SSHD"
# Note: authoritative `nginx -t` / `sshd -t` run as root in test.sh (in-container).

[ $fail = 0 ] && { echo "lint OK"; } || { echo "lint FAILED"; exit 1; }
