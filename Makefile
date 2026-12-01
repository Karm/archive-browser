.PHONY: help build-ssg build-docs deploy-docs lint test deploy deploy-only deploy-public clean playtest

GRAALVM_HOME ?= $(HOME)/JDKs/mandrel-java25-25.0.4.1-Final
JAVA_HOME ?= $(HOME)/JDKs/openjdk-21
DEPLOY_HOST ?=
DEPLOY_USER ?= root
SSH_KEY ?= ~/.ssh/id_rsa
JENKINS_PUBKEY ?=
RSYNC_USER ?= example_user
CONTACT_EMAIL ?= karm@ibm.com
DEPLOY_SUBTITLE ?= Browse build artifacts and test results. Click a job to view details.
NGINX_TLS_DOMAIN ?=
PROXY_JUMP ?=
UPLOAD_SSH_PORT ?= 22
# SSG runtime tuning (set in the ssg.service systemd unit; no rebuild needed)
SSG_WATCH_CRON ?= 0/30 * * * * ?
SSG_REAPER_CRON ?= 0 0/30 * * * ?
SSG_REAPER_AGE_MINUTES ?= 30
SSG_WORKER_POOL_SIZE ?= 10
# fail2ban jail tuning (only applied when ENABLE_FAIL2BAN=true)
FAIL2BAN_MAXRETRY ?= 3
FAIL2BAN_BANTIME ?= 3600
FAIL2BAN_FINDTIME ?= 600
VERSION ?= $(shell git describe --always --dirty 2>/dev/null || echo "unknown")

help:
	@echo "Archive Browser Build & Deployment Targets:"
	@echo "  build-ssg        - Build SSG native binary"
	@echo "  build-docs       - Generate HTML from markdown docs"
	@echo "  deploy-docs      - Deploy docs only (no SSG rebuild, no service restart)"
	@echo "  lint             - Fast container-free checks (syntax + rendered configs)"
	@echo "  test             - End-to-end tests in CentOS Stream containers (needs podman)"
	@echo "  playtest         - Build and prepare playtest container"
	@echo "  deploy           - Build SSG and deploy (feature-based configuration)"
	@echo "  deploy-only      - Deploy without rebuilding SSG"
	@echo "  clean            - Clean build artifacts"
	@echo ""
	@echo "Configuration Variables (Feature Flags):"
	@echo "  RSYNC_USER       - User for artifact uploads (default: example_user)"
	@echo "  CONTACT_EMAIL    - Contact email for docs footer (default: karm@ibm.com)"
	@echo "  DEPLOY_SUBTITLE  - Landing page subtitle (default: Browse build artifacts...)"
	@echo "  NGINX_TLS_DOMAIN - Domain for Let's Encrypt certs (empty = HTTP-only)"
	@echo "  UPLOAD_SSH_PORT  - SSH port for uploads (22 = main sshd, other = separate sshd)"
	@echo "  PROXY_JUMP       - SSH proxy jump host (optional)"
	@echo ""
	@echo "Feature Flags (set to true/false):"
	@echo "  ENABLE_FAIL2BAN     - Enable fail2ban (default: false)"
	@echo "  ENABLE_SELINUX_PORT - Label upload port in SELinux (default: false)"
	@echo ""
	@echo "Note: host firewall is NOT managed by this project - control it at the"
	@echo "      cloud-provider level (open 80/443 and the upload SSH port)."
	@echo ""
	@echo "Usage Examples:"
	@echo "  # Simple internal deployment (HTTP, port 22)"
	@echo "  make deploy DEPLOY_HOST=192.168.1.100 JENKINS_PUBKEY=~/.ssh/jenkins.pub"
	@echo "  "
	@echo "  # Public deployment (HTTPS, separate sshd, fail2ban)"
	@echo "  make deploy DEPLOY_HOST=ci.modcluster.io DEPLOY_USER=karm \\"
	@echo "    NGINX_TLS_DOMAIN=ci.modcluster.io UPLOAD_SSH_PORT=42424 \\"
	@echo "    ENABLE_FAIL2BAN=true ENABLE_SELINUX_PORT=true \\"
	@echo "    PROXY_JUMP=jump.example.com JENKINS_PUBKEY=~/.ssh/jenkins.pub \\"
	@echo "    DEPLOY_SUBTITLE='This is an intentionally PUBLIC archive browser.'"

build-ssg:
	@echo "Building SSG native binary..."
	cd ssg && \
		JAVA_HOME=$(JAVA_HOME) \
		GRAALVM_HOME=$(GRAALVM_HOME) \
		PATH=$(JAVA_HOME)/bin:$(GRAALVM_HOME)/bin:$$PATH \
		./mvnw clean package -Pnative -DskipTests
	@# Quarkus adds -runner suffix to native builds, rename to expected name
	@if [ -f ssg/target/ssg-runner-runner ]; then \
		mv ssg/target/ssg-runner-runner ssg/target/ssg-runner; \
	fi
	@echo "Binary: ssg/target/ssg-runner"
	@ls -lh ssg/target/ssg-runner

build-docs:
	@echo "Building documentation HTML files..."
	@echo "Contact email: $(CONTACT_EMAIL)"
	@for mdfile in docs/*.md; do \
		if [ -f "$$mdfile" ]; then \
			./md2html.sh "$$mdfile" "$(CONTACT_EMAIL)"; \
		fi; \
	done
	@echo "Documentation built successfully"

deploy-docs: build-docs
	@if [ -z "$(DEPLOY_HOST)" ]; then \
		echo "ERROR: DEPLOY_HOST not set"; \
		echo "Usage: make deploy-docs DEPLOY_HOST=192.168.1.100"; \
		exit 1; \
	fi
	@echo "Deploying documentation to $(DEPLOY_HOST):/var/www/html/"
	@echo "Contact: $(CONTACT_EMAIL)"
	scp -i $(SSH_KEY) docs/*.html docs/*.md $(DEPLOY_USER)@$(DEPLOY_HOST):/var/www/html/
	@echo "Documentation deployed successfully (no services restarted)"

lint:
	./lint.sh

test: build-ssg build-docs
	./test.sh

playtest: build-docs
	@echo "Building playtest container..."
	./play-locally.sh /home/karm/playtest_jobs

deploy: build-ssg build-docs
	@if [ -z "$(DEPLOY_HOST)" ]; then \
		echo "ERROR: DEPLOY_HOST not set"; \
		echo "Usage: make deploy DEPLOY_HOST=192.168.1.100"; \
		exit 1; \
	fi
	@echo "=========================================="
	@echo "Deploying Archive Browser"
	@echo "=========================================="
	@echo "Target: $(DEPLOY_HOST)"
	@echo "Version: $(VERSION)"
	@echo "Upload user: $(RSYNC_USER)"
	@echo "Contact: $(CONTACT_EMAIL)"
	@echo "Subtitle: $(DEPLOY_SUBTITLE)"
	@if [ -n "$(NGINX_TLS_DOMAIN)" ]; then \
		echo "TLS: HTTPS enabled for $(NGINX_TLS_DOMAIN)"; \
	else \
		echo "TLS: HTTP-only"; \
	fi
	@echo "Upload SSH port: $(UPLOAD_SSH_PORT)"
	@if [ "$(UPLOAD_SSH_PORT)" != "22" ]; then \
		echo "  -> Separate sshd will be configured"; \
	else \
		echo "  -> Using main sshd"; \
	fi
	@if [ "$(ENABLE_FAIL2BAN)" = "true" ]; then \
		echo "fail2ban: enabled"; \
	fi
	@if [ "$(ENABLE_SELINUX_PORT)" = "true" ]; then \
		echo "SELinux port labeling: enabled"; \
	fi
	@echo ""
	@if [ -n "$(PROXY_JUMP)" ]; then \
		SSH_ARGS="-o ProxyJump=$(PROXY_JUMP)"; \
	else \
		SSH_ARGS=""; \
	fi; \
	EXTRA_VARS="deploy_hostname=$(DEPLOY_HOST) deploy_version=$(VERSION) rsync_user=$(RSYNC_USER) deploy_contact_email=$(CONTACT_EMAIL) deploy_subtitle='$(DEPLOY_SUBTITLE)' nginx_tls_domain=$(NGINX_TLS_DOMAIN) upload_ssh_port=$(UPLOAD_SSH_PORT) ssg_watch_cron='$(SSG_WATCH_CRON)' ssg_reaper_cron='$(SSG_REAPER_CRON)' ssg_reaper_age_minutes=$(SSG_REAPER_AGE_MINUTES) ssg_worker_pool_size=$(SSG_WORKER_POOL_SIZE) fail2ban_maxretry=$(FAIL2BAN_MAXRETRY) fail2ban_bantime=$(FAIL2BAN_BANTIME) fail2ban_findtime=$(FAIL2BAN_FINDTIME)"; \
	if [ "$(ENABLE_FAIL2BAN)" = "true" ]; then \
		EXTRA_VARS="$$EXTRA_VARS enable_fail2ban=true"; \
	fi; \
	if [ "$(ENABLE_SELINUX_PORT)" = "true" ]; then \
		EXTRA_VARS="$$EXTRA_VARS enable_selinux_port=true"; \
	fi; \
	if [ -n "$(JENKINS_PUBKEY)" ] && [ -f "$(JENKINS_PUBKEY)" ]; then \
		EXTRA_VARS="$$EXTRA_VARS jenkins_pubkey_file=$(JENKINS_PUBKEY)"; \
		echo "Configuring Jenkins SSH key: $(JENKINS_PUBKEY)"; \
	fi; \
	if [ "$(DEPLOY_USER)" != "root" ]; then \
		cd ansible && ansible-playbook -i "$(DEPLOY_HOST)," playbook.yml \
			-u $(DEPLOY_USER) --become --ask-become-pass \
			--private-key=$(SSH_KEY) \
			--ssh-common-args="$$SSH_ARGS" \
			--extra-vars "$$EXTRA_VARS"; \
	else \
		cd ansible && ansible-playbook -i "$(DEPLOY_HOST)," playbook.yml \
			-u $(DEPLOY_USER) \
			--private-key=$(SSH_KEY) \
			--ssh-common-args="$$SSH_ARGS" \
			--extra-vars "$$EXTRA_VARS"; \
	fi
	@echo ""
	@echo "=========================================="
	@echo "Deployment Complete!"
	@echo "=========================================="

deploy-only: build-docs
	@if [ -z "$(DEPLOY_HOST)" ]; then \
		echo "ERROR: DEPLOY_HOST not set"; \
		echo "Usage: make deploy-only DEPLOY_HOST=192.168.1.100"; \
		exit 1; \
	fi
	@if [ ! -f "ssg/target/ssg-runner" ]; then \
		echo "ERROR: SSG binary not found at ssg/target/ssg-runner"; \
		echo "Run 'make build-ssg' first or use 'make deploy' to build and deploy"; \
		exit 1; \
	fi
	@$(MAKE) deploy SKIP_BUILD=1

# Legacy target - redirect to feature-based deploy with public defaults
deploy-public: build-ssg build-docs
	@echo "⚠️  Note: deploy-public is a legacy target. Use 'make deploy' with feature flags."
	@echo ""
	@$(MAKE) deploy \
		UPLOAD_SSH_PORT=$(if $(UPLOAD_SSH_PORT),$(UPLOAD_SSH_PORT),42424) \
		ENABLE_FAIL2BAN=true \
		ENABLE_SELINUX_PORT=true

clean:
	cd ssg && ./mvnw clean
	rm -f ssg/target/ssg-runner
	rm -f docs/*.html
