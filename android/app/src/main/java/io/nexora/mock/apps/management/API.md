# Podman management

The Podman tab opens `PodmanPane` with the selected profile's Apps repository. Containers appear individually. Search matches container names case-insensitively, and the All, Running and Stopped counts reflect the full container inventory. Failed, paused and installing containers remain under All. The Resources menu opens Pods, Images, Volumes and Networks.

The container sheet offers state-appropriate Start or Stop, Restart when eligible, View logs and guarded Remove. Logs show the existing simulated event feed for the owning app. Removal has a confirmation dialog and passes the repository's name-bound confirmation after the user confirms. The repository revalidates lifecycle state, dependencies and active jobs, and removes the container reference while retaining volumes and virtual app data. Non-container resource actions keep their existing guards and typed removal confirmation.

Run `./tools/nexora-build.sh :app:assembleDebug :app:testDebugUnitTest` from the workspace root. Focused JVM coverage checks search and status matching, dependency guards and persistent data references after container removal.
