# Integration Guide

Uploading JUnit results and build artifacts to the Archive Browser - from Jenkins,
or from any shell (Linux or Windows). Uploads are rsync-only to a restricted
account; the server processes a build when it sees a `.done` sentinel.

## Contents

- [Layout and classification](#layout-and-classification)
- [Upload rules (rrsync)](#upload-rules-rrsync)
- [Build identifier](#build-identifier)
- [Console log and result](#console-log-and-result)
- [Jenkins](#jenkins) - helper, declarative, scripted, matrix, mixed, displayName, tested
- [Non-Jenkins uploads](#non-jenkins-uploads) - Linux shell, Windows PowerShell
- [SSH key setup](#ssh-key-setup)
- [Troubleshooting](#troubleshooting)

---

## Layout and classification

```
/jobs/<JOB>/builds/<BUILD_ID>/
├── test-results/     # JUnit XMLs, nested dirs fine (any .xml here -> JUnit job)
├── archive/          # build outputs + any files, nested dirs fine, paths kept
├── log               # console output, must end with "Finished: <RESULT>"
├── build.xml         # optional, carries <displayName>
├── .done             # required sentinel, triggers processing (server removes it)
├── .tested           # optional, build jobs only
└── .processed        # immutable epoch-ms timestamp, created by the server
```

Classification:

1. **JUnit job** - `test-results/` holds any `.xml`, or `archive/` holds a `TEST-*.xml` at any depth.
2. **Build-artifact job** - otherwise, when `archive/` or `log` exists.
3. Else - plain file listing.

The report counts every `.xml` under a path containing `test-results`,
`surefire-reports`, or `failsafe-reports` (except `failsafe-summary.xml`) with a
`<testsuite>` root. Keep each XML in one place only, or its tests count twice.

---

## Upload rules (rrsync)

The account is `rrsync`-restricted to `/jobs/`:

- **rsync only** - no remote `mkdir`/`touch`/shell. `ssh host "cmd"` fails with
  `Not invoked via sshd` / `SSH_ORIGINAL_COMMAND does not run rsync`.
- **Paths are relative to `/jobs/`** - the destination is exactly `user@host:.`.
  Not `/jobs/...` (becomes `/jobs/jobs/...`), not `./` (rejected as unsafe).
- **Mirror the layout locally** - stage `upload/<JOB>/builds/<ID>/...` and rsync
  the contents of `upload/` to `:.`; rsync creates missing parents.
- **Send `.done` last, in its own rsync** - otherwise the server may process a
  partial build.
- **`--delete` / `--remove*` are rejected.**
- **Keep host-key checking on** - pin the server key in `known_hosts`.

---

## Build identifier

`<BUILD_ID>` is an arbitrary string. It must be **unique per job and survive CI
redeployments** (where counters like `BUILD_NUMBER` reset to 1). Reusing an id
overwrites that build's data. Guaranteeing uniqueness is the uploader's
responsibility. The examples use `${BUILD_NUMBER}-${currentTimeMillis()}`.

---

## Console log and result

`log` must end with a line `Finished: <RESULT>` (`SUCCESS`, `FAILURE`, `ABORTED`,
or `UNSTABLE`); the server reads it from the last 1000 lines. Jenkins emits that
line only after the build ends, so append it yourself. Options:

Jenkins, from the build object:

```groovy
def log = currentBuild.rawBuild.getLog(100000).join('\n')
writeFile file: "upload/${base}/log", text: "${log}\nFinished: ${currentBuild.currentResult}\n"
```

Jenkins, over HTTP:

```groovy
sh '''curl -fsS -u "$JU:$JT" "${BUILD_URL}consoleText" -o "upload/${BASE}/log"
      printf '\nFinished: %s\n' "$RESULT" >> "upload/${BASE}/log"'''
```

Any build with an existing log file:

```bash
cp build.log "upload/${BASE}/log" && echo "Finished: SUCCESS" >> "upload/${BASE}/log"
```

In a scripted `try/finally`, `currentBuild.currentResult` is still `SUCCESS` after
a stage throws - set it yourself:

```groovy
def finished = 'SUCCESS'
try { /* stages */ }
catch (Throwable e) { finished = e.toString().contains('FlowInterruptedException') ? 'ABORTED' : 'FAILURE'; throw e }
finally { /* write log with "Finished: ${finished}", then upload */ }
```

---

## Jenkins

### Upload helper

Sends `upload/` then the `.done` sentinel separately. Define it at the top level.

```groovy
def uploadToArchive(String base) {
    withCredentials([sshUserPrivateKey(credentialsId: 'fileserver-ssh-key',
                                       keyFileVariable: 'KEY', usernameVariable: 'ARCHIVE_USER')]) {
        withEnv(["BASE=${base}"]) {
            sh '''
                set -e
                SSH="ssh -i $KEY -o IdentitiesOnly=yes -o BatchMode=yes -o StrictHostKeyChecking=yes"
                TARGET="${ARCHIVE_USER}@fileserver:."
                rsync -rt --omit-dir-times --timeout=60 -e "$SSH" upload/ "$TARGET"
                mkdir -p "done/${BASE}" && touch "done/${BASE}/.done"
                rsync -rt --omit-dir-times --timeout=60 -e "$SSH" done/ "$TARGET"
                rm -rf upload done
            '''
        }
    }
}
```

The agent needs `rsync` and `ssh`. Upload from `post { always }` (or `finally`)
so failed and aborted builds are archived too; wrap it in
`catchError(buildResult: 'UNSTABLE', stageResult: 'UNSTABLE')` so an upload
failure does not flip the build result.

### Declarative - JUnit

```groovy
pipeline {
    agent any
    stages { stage('Test') { steps { sh 'mvn clean verify' } } }
    post { always { script {
        def base = "${env.JOB_NAME}/builds/${env.BUILD_NUMBER}-${currentTimeMillis()}"
        sh "mkdir -p upload/${base}/test-results"
        sh "cp target/surefire-reports/*.xml target/failsafe-reports/*.xml upload/${base}/test-results/ || true"
        def log = currentBuild.rawBuild.getLog(100000).join('\n')
        writeFile file: "upload/${base}/log", text: "${log}\nFinished: ${currentBuild.currentResult}\n"
        uploadToArchive(base)
    } } }
}
```

### Scripted - JUnit

```groovy
node {
    def base = "${env.JOB_NAME}/builds/${env.BUILD_NUMBER}-${currentTimeMillis()}"
    def finished = 'SUCCESS'
    try { stage('Test') { sh 'mvn clean verify' } }
    catch (Throwable e) { finished = e.toString().contains('FlowInterruptedException') ? 'ABORTED' : 'FAILURE'; throw e }
    finally {
        sh "mkdir -p upload/${base}/test-results"
        sh "cp target/*-reports/*.xml upload/${base}/test-results/ || true"
        def log = currentBuild.rawBuild.getLog(100000).join('\n')
        writeFile file: "upload/${base}/log", text: "${log}\nFinished: ${finished}\n"
        uploadToArchive(base)
    }
}
```

### Build artifacts

```groovy
post { always { script {
    def base = "${env.JOB_NAME}/builds/${env.BUILD_NUMBER}-${currentTimeMillis()}"
    sh "mkdir -p upload/${base}/archive"
    sh "cp dist/*.tar.gz dist/*.sha256 upload/${base}/archive/"
    def log = currentBuild.rawBuild.getLog(100000).join('\n')
    writeFile file: "upload/${base}/log", text: "${log}\nFinished: ${currentBuild.currentResult}\n"
    uploadToArchive(base)
} } }
```

A build-job page lists only files **directly** in `archive/`, and features the
latest successful build (status `SUCCESS` with a `*.tar.gz`/`*.zip` in `archive/`).

To keep a deep tree under `archive/`, copy preserving paths:

```bash
find . -path ./upload -prune -o -type f \( \
    -path '*/target/surefire-reports/*.xml' -o -path '*/target/failsafe-reports/*.xml' \) \
    -exec cp --parents {} "upload/${BASE}/archive/${REPO}/" \;
```

Any `TEST-*.xml` under `archive/` makes it a JUnit job; files stay reachable by URL.

### Matrix

Nesting depth and axis names are irrelevant; only the `builds/<ID>` leaf matters.
Each cell uploads its own tree and its own `.done`.

```groovy
environment { BUILD_ID_UNIQUE = "${env.BUILD_NUMBER}-${currentTimeMillis()}" }
post { always { script {
    def base = "${env.JOB_NAME}/configurations/axis-PLATFORM/${PLATFORM}/axis-ARCH/${ARCH}/builds/${BUILD_ID_UNIQUE}"
    sh "mkdir -p upload/${base}/archive && cp dist/*.tar.gz upload/${base}/archive/"
    def log = currentBuild.rawBuild.getLog(100000).join('\n')
    writeFile file: "upload/${base}/log", text: "${log}\nFinished: ${currentBuild.currentResult}\n"
    uploadToArchive(base)
} } }
```

```
/jobs/<JOB>/configurations/axis-PLATFORM/linux/axis-ARCH/x86_64/builds/<ID>/{archive/,log,.done,.processed}
```

### Mixed (JUnit + artifacts)

A job with JUnit XMLs **and** files under `archive/` is a JUnit job; the archive
files stay reachable by URL. Keep each XML in `test-results/` or under `archive/`,
never both.

### displayName

`build.xml` is optional; its `<displayName>` is the build's name in the UI. Escape
`&`, `<`, `>` if the value can contain them.

```groovy
writeFile file: "upload/${base}/build.xml", text: """<?xml version='1.1' encoding='UTF-8'?>
<build>
  <displayName>${displayName}</displayName>
</build>
"""
```

### Marking a build tested

Build jobs only. A later job rsyncs a `.tested` file into the build directory and
re-sends `.done`. No `.tested` -> Untested; empty -> Tested; content starting with
`http://`/`https://` -> Tested with a link. `BUILD_ID` must be the exact id uploaded.

```groovy
def base = "${params.BUILD_JOB_NAME}/builds/${params.BUILD_ID}"
sh "mkdir -p upload/${base}"
writeFile file: "upload/${base}/.tested", text: "${env.BUILD_URL}\n"
uploadToArchive(base)
```

---

## Non-Jenkins uploads

The pattern is identical: stage `upload/<BASE>/...`, write `log` ending in
`Finished: <RESULT>`, rsync `upload/` to `user@host:.`, then rsync `.done`
separately. Only an rsync-capable SSH client is required.

### Linux shell

```bash
#!/usr/bin/env bash
set -e
USER=example_user ; HOST=fileserver ; PORT=42424
KEY=~/.ssh/archive_key ; SRV_HOSTKEY='ssh-ed25519 AAAA...'
PROXY_USER=jump ; PROXY_HOST=jump.example.com ; PROXY_HOSTKEY='ssh-ed25519 AAAA...'   # optional
BASE="myproject/builds/${BUILD_COUNTER}-$(date +%s)"   # unique per job

chmod 600 "$KEY"
mkdir -p "upload/$BASE/archive"
cp dist/*.tar.gz dist/*.sha256 "upload/$BASE/archive/"
cp build.log "upload/$BASE/log"; echo "Finished: SUCCESS" >> "upload/$BASE/log"

# known_hosts: bracket the host name when the port is not 22
[ "$PORT" = 22 ] && KH="$HOST" || KH="[$HOST]:$PORT"
printf '%s %s\n' "$KH" "$SRV_HOSTKEY" > known_hosts
[ -n "$PROXY_HOST" ] && printf '%s %s\n' "$PROXY_HOST" "$PROXY_HOSTKEY" >> known_hosts

cat > ssh_config <<EOF
Host *
    BatchMode yes
    StrictHostKeyChecking yes
    UserKnownHostsFile known_hosts
Host $HOST
    Port $PORT
    ${PROXY_HOST:+ProxyJump $PROXY_USER@$PROXY_HOST}
    IdentityFile $KEY
    IdentitiesOnly yes
EOF

SSH="ssh -F ssh_config" ; TARGET="$USER@$HOST:."
rsync -rt --omit-dir-times --timeout=60 -e "$SSH" upload/ "$TARGET"
mkdir -p "done/$BASE" && touch "done/$BASE/.done"
rsync -rt --omit-dir-times --timeout=60 -e "$SSH" done/ "$TARGET"
rm -rf upload done known_hosts ssh_config
```

### Windows PowerShell (rsync/ssh via Cygwin)

Windows has no native rsync; drive Cygwin's `rsync`/`ssh` from PowerShell. Three
Windows-specific points: lock down the key with `icacls`, convert the key path
with `cygpath`, and write the bash script with LF line endings.

```powershell
$User='example_user'; $Host_='fileserver'; $Port='42424'
$Key='C:\keys\archive_key'; $SrvHostKey='ssh-ed25519 AAAA...'
$ProxyUser='jump'; $ProxyHost='jump.example.com'; $ProxyHostKey='ssh-ed25519 AAAA...'  # optional, else ''
$Base="myproject/builds/$($env:BUILD_COUNTER)-$([int](Get-Date -UFormat %s))"

# 1. Lock down the private key for the current user only.
icacls.exe $Key /reset | Out-Null
icacls.exe $Key /inheritance:r | Out-Null
icacls.exe $Key /grant:r "$($env:USERNAME):(R)" | Out-Null

# 2. Stage the tree.
New-Item -ItemType Directory -Force "archive-upload/$Base/archive" | Out-Null
Copy-Item dist\*.zip,dist\*.sha256 "archive-upload/$Base/archive/"
Copy-Item build.log "archive-upload/$Base/log"
Add-Content "archive-upload/$Base/log" "`nFinished: SUCCESS"

# 3. known_hosts: bracket the host when the port is not 22.
$KH = if ($Port -eq '22') { $Host_ } else { "[$Host_]:$Port" }

# 4. Build an LF-only bash script and run it through Cygwin bash.
$proxyKH   = if ($ProxyHost) { "printf '%s %s\n' '$ProxyHost' '$ProxyHostKey' >> known_hosts" } else { '' }
$proxyLine = if ($ProxyHost) { "    ProxyJump $ProxyUser@$ProxyHost" } else { '' }
$sh = @"
#!/usr/bin/env bash
set -e
printf '%s %s\n' '$KH' '$SrvHostKey' > known_hosts
$proxyKH
cat > ssh_config <<EOF
Host *
    BatchMode yes
    StrictHostKeyChecking yes
    UserKnownHostsFile known_hosts
Host $Host_
    Port $Port
$proxyLine
    IdentityFile `$(cygpath -u '$Key')
    IdentitiesOnly yes
EOF
SSH="ssh -F ssh_config" ; TARGET="$User@$Host_:."
rsync -rt --omit-dir-times --timeout=60 -e "`$SSH" archive-upload/ "`$TARGET"
mkdir -p "done-upload/$Base" && touch "done-upload/$Base/.done"
rsync -rt --omit-dir-times --timeout=60 -e "`$SSH" done-upload/ "`$TARGET"
rm -rf archive-upload done-upload known_hosts ssh_config
"@
$lf = $sh -replace "`r`n","`n"
[System.IO.File]::WriteAllText("upload.sh", $lf, (New-Object System.Text.UTF8Encoding $false))

$bash = @('C:\tools\cygwin\bin\bash.exe','C:\cygwin64\bin\bash.exe') | Where-Object { Test-Path $_ } | Select-Object -First 1
& $bash upload.sh
if ($LASTEXITCODE -ne 0) { throw "upload failed ($LASTEXITCODE)" }
```

Pinning `HostKeyAlgorithms ssh-ed25519` additionally is fine only if every host
(including the jump host) presents an ed25519 key matching its `known_hosts` line.

---

## SSH key setup

Generate a dedicated key and deploy it; the playbook installs it `rrsync`-restricted:

```bash
ssh-keygen -t ed25519 -f ~/.ssh/jenkins_fileserver -N ""
make deploy DEPLOY_HOST=fileserver JENKINS_PUBKEY=~/.ssh/jenkins_fileserver.pub
```

Resulting `authorized_keys` entry:

```
command="/usr/bin/rrsync /jobs/",no-agent-forwarding,no-port-forwarding,no-pty,no-user-rc,no-X11-forwarding ssh-ed25519 AAAA...
```

Without `JENKINS_PUBKEY`, add that line manually (with the `command=...`
restriction) as an admin on the server. Do not use `ssh-copy-id` - it installs an
unrestricted key with shell access. Test:

```bash
rsync -rt -e "ssh -i ~/.ssh/jenkins_fileserver" /tmp/t/ example_user@fileserver:.   # works
ssh -i ~/.ssh/jenkins_fileserver example_user@fileserver "ls"                       # fails by design
```

For a managed Jenkins credential: *Manage Jenkins -> Credentials -> SSH Username with
private key*, username `example_user`, used via `withCredentials([sshUserPrivateKey(...)])`.

---

## Troubleshooting

The upload account cannot run commands; server-side checks (`ls`, `journalctl -u ssg`)
need an admin account on the host.

- **Job not showing up** - confirm `.done` reached the build directory (the server
  removes it after processing; it scans on `SSG_WATCH_CRON`). Wrong path is common:
  rsync to `:.` with the tree `upload/<JOB>/builds/<ID>/`; `/jobs/...` lands in `/jobs/jobs/...`.
- **`unsafe arg` / `Not invoked via sshd`** - destination was `./`, or a remote
  command was used. Use `user@host:.`, rsync only.
- **Status "Unknown"** - `log` lacks `Finished: <RESULT>` in its last 1000 lines.
- **XMLs not parsed** - under `test-results/` any `.xml` works; under `archive/`
  they must be `TEST-*.xml`. Counted files need a `<testsuite>` root. Verify with
  `xmllint --noout`.
- **Tests counted twice** - the same XML is in two places. Keep one.
- **displayName missing** - `build.xml` not in the build dir, or no `<displayName>`.
- **`.tested` ignored** - build jobs only; re-send `.done` after it; link needs an
  `http(s)://` prefix.
