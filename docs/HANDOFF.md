# Leafgram handoff

[First installation](../README.md) · [All steps](README.md) · [Hosting](HOSTING.md) · [Earlier handoff](archive/HANDOFF_1_10.md)

## Last verified server release

On 20 December 2026 the Windows checkout, GitHub main branch, Azure checkout and deployed version marker matched `901403edab2af6ef3906cb4264cae392eec32e87`. This is the reference point for [Step 12](steps/STEP_12.md). Later documentation and test commits can move the source ahead of the installed service.

| Item | Check |
|---|---|
| Source | `git status -sb` and `git rev-parse HEAD` at the project root |
| Installed release | `sudo cat /opt/leafgram/DEPLOYMENT_COMMIT` |
| Installed JAR | `sudo sha256sum /opt/leafgram/chat-server-0.1.0-SNAPSHOT.jar` |
| Recorded JAR checksum | `0ec3ad1d1c2e75200b729589f7751c18f10f8df7feed777a41f9297e4b96bb74` for that exact deployed artifact |
| Service | `systemctl show leafgram -p ActiveState -p SubState -p NRestarts -p Result` |
| Persistent data | PostgreSQL, `PMS_FILES_DIR` and `PMS_RECORDINGS_DIR`, backed up separately from source |

## Synchronise a checkout

Check `git status -sb` on each machine first. If reviewing an existing local tracking branch such as `docs/leafgram-setup-stress`, use `git pull --ff-only` on that clean branch. Review any local changes before updating. Keep old patches and stashes separate from already integrated work.

After changes merge into `main`, use this block on a clean `main` checkout on Windows and in `~/leafgram` on Azure.

```shell
git fetch origin main
git merge --ff-only origin/main
git status -sb
git rev-parse HEAD
git rev-parse origin/main
```

The last two hashes should match. On Azure run `git diff --name-only "$(sudo cat /opt/leafgram/DEPLOYMENT_COMMIT)" HEAD`. If only README, docs and chat-tests changed, leave the JAR, service and deployment marker untouched. Follow [the deployment procedure](HOSTING.md) for runtime changes.

## Prepare a source submission

1. Review `git ls-tree -r --name-only HEAD` and the commit ID. Include the source, Maven configuration, scripts, tests and documentation.
2. Run `git archive --format=zip --output=../Leafgram-source.zip HEAD`. This includes tracked files at the selected revision. Git history and uncommitted edits stay outside the archive.
3. Include the [test instructions](TESTING.md) and identify which runs were actually performed on the selected revision. The original 11 temporary Java sources are historical evidence. Four workloads are represented by `StressSuite` and five finalisation scenarios by `FileFinishRecoveryDemo`.
4. Keep production configuration, passwords, private keys, databases and personal data out of the package. A backup of `/opt/leafgram` and `/etc/leafgram` covers the runtime and configuration only. See [database and storage backups](DATABASE.md).
