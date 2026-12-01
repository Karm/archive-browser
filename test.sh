#!/usr/bin/env bash
# End-to-end: deploy the playbook into CentOS containers in two feature
# configurations and assert the result. One playbook, flags toggled:
#   dev/HTTP   on Stream 10  (what playtest/HTTP deploys look like)
#   full/HTTPS on Stream 9   (TLS + separate upload sshd + fail2ban + SELinux)
set -uo pipefail
cd "$(dirname "$0")"

command -v podman >/dev/null || { echo "podman required"; exit 1; }
[ -f ssg/target/ssg-runner ] || { echo "build SSG first: make build-ssg"; exit 1; }

fail=0
check(){ local d=$1; shift; printf '  %-38s' "$d"; if "$@" >/dev/null 2>&1; then echo OK; else echo FAIL; fail=1; fi; }
not(){ ! "$@"; }

VERSION=$(git describe --always --dirty 2>/dev/null || echo test)
DEV=ab-dev-$$ FULL=ab-full-$$ CERTS=$(mktemp -d)
trap 'podman rm -f "$DEV" "$FULL" >/dev/null 2>&1; rm -rf "$CERTS"' EXIT

# run_pb NAME IMAGE EXTRAVARS [podman-run-opts]
run_pb(){
  podman run -d --name "$1" ${4:-} "quay.io/centos/centos:$2" sleep infinity >/dev/null
  ( cd ansible && ansible-playbook playbook.yml --connection=podman -i "$1," --skip-tags=systemd \
      --extra-vars "ansible_python_interpreter=/usr/bin/python3 ansible_become=no $3" ) \
      </dev/null >"/tmp/pb-$1.log" 2>&1 || true
  podman exec "$1" nginx >/dev/null 2>&1 || true   # start nginx (no systemd in container)
}

# ssg_checks CONTAINER - validate committed golden output (string build IDs, ordering)
ssg_checks(){
  local c=$1 d=/jobs/test-string-builds
  [ -d playtest_jobs/test-string-builds ] || { echo "  (skip SSG checks: no fixture)"; return; }
  podman cp playtest_jobs/test-string-builds "$c:/jobs/" >/dev/null
  check "SSG build-id kept as string" podman exec "$c" grep -q 'v1.2.3-build-456' "$d/builds/v1.2.3-build-456/report.json"
  check "SSG trend has both builds"   podman exec "$c" sh -c "grep -q v1.2.3-build-456 $d/trend.json && grep -q 99-1793054677 $d/trend.json"
  local first t1 t2 exp
  first=$(podman exec "$c" sh -c "grep -m1 '\"build\"' $d/trend.json" | sed -E 's/.*: *"([^"]+)".*/\1/')
  t1=$(podman exec "$c" cat "$d/builds/v1.2.3-build-456/.processed")
  t2=$(podman exec "$c" cat "$d/builds/99-1793054677/.processed")
  exp=$([ "$t1" -gt "$t2" ] && echo v1.2.3-build-456 || echo 99-1793054677)
  check "SSG trend newest-first" test "$first" = "$exp"
}

echo "== dev / HTTP (CentOS Stream 10) =="
run_pb "$DEV" stream10 "deploy_version=$VERSION deploy_hostname=localhost deploy_contact_email=karm@ibm.com"
check "playbook applied"           grep -q "failed=0" "/tmp/pb-$DEV.log"
check "nginx serves landing page"  podman exec "$DEV" sh -c "curl -sf http://localhost/ | grep -q 'Archive Browser'"
check "docs under /var/www/html"   podman exec "$DEV" test -f "/var/www/html/General HOW-TO.md"
check "/jobs has no static files"  not podman exec "$DEV" sh -c "ls /jobs/*.html /jobs/*.css 2>/dev/null | grep -q ."
check "/jobs ACL grants nginx rx"  podman exec "$DEV" sh -c "getfacl /jobs 2>/dev/null | grep -q 'group:nginx:r-x'"
check "rrsync packaged"            podman exec "$DEV" test -x /usr/bin/rrsync
check "SSG binary starts"          podman exec "$DEV" sh -c "timeout 3 /opt/ssg-runner >/tmp/s.log 2>&1; grep -qi quarkus /tmp/s.log"
ssg_checks "$DEV"

echo "== full / HTTPS (CentOS Stream 9) =="
openssl req -x509 -nodes -newkey rsa:2048 -subj /CN=test.local -days 1 \
  -keyout "$CERTS/privkey.pem" -out "$CERTS/fullchain.pem" >/dev/null 2>&1
mkdir -p "$CERTS/live/test.local" && cp "$CERTS"/*.pem "$CERTS/live/test.local/"
run_pb "$FULL" stream9 \
  "nginx_tls_domain=test.local upload_ssh_port=42424 enable_fail2ban=true enable_selinux_port=true deploy_version=$VERSION deploy_contact_email=a@b.c" \
  "-v $CERTS/live:/etc/letsencrypt/live:Z"
check "playbook applied"           grep -q "failed=0" "/tmp/pb-$FULL.log"
check "nginx config valid"         podman exec "$FULL" nginx -t
check "TLS 1.3 configured"         podman exec "$FULL" grep -q "ssl_protocols TLSv1.3" /etc/nginx/nginx.conf
check "security headers present"   podman exec "$FULL" grep -q "Strict-Transport-Security" /etc/nginx/nginx.conf
check "HTTP->HTTPS redirect"       podman exec "$FULL" grep -q "return 301 https" /etc/nginx/nginx.conf
check "sshd-upload config valid"   podman exec "$FULL" /usr/sbin/sshd -t -f /etc/ssh/sshd_upload.conf
check "fail2ban jail deployed"     podman exec "$FULL" test -f /etc/fail2ban/jail.d/sshd-upload.conf
check "upload sshd unit deployed"  podman exec "$FULL" test -f /etc/systemd/system/sshd-upload.service
check "rrsync packaged"            podman exec "$FULL" rpm -q rsync-rrsync

[ $fail = 0 ] && echo "ALL TESTS PASSED" || { echo "TESTS FAILED"; exit 1; }
