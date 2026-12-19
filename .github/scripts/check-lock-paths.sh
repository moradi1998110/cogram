#!/usr/bin/env bash
# Every place that shows the app locked must let the strict lock's machine know (StrongLock.onAppLocked, directly or
# through LaunchActivity.showPasscodeActivity), or the content key would stay in memory behind a lock screen.
# Allowed without it: SharedConfig, which reads the saved state, and the boot receiver, as the app starts with the key
# shut anyway.
set -euo pipefail
cd "$(dirname "$0")/../.."
failed=0
while IFS= read -r file; do
  case "$file" in
    */messenger/SharedConfig.java|*/messenger/AppStartReceiver.java|*/cogram/StrongLock.java) continue ;;
  esac
  if ! grep -qE 'StrongLock\.onAppLocked\(|\)\.showPasscodeActivity\(' "$file"; then
    echo "::error file=$file::shows the app locked without StrongLock.onAppLocked (the content key would stay in memory)"
    failed=1
  fi
done < <(grep -rlE 'appLocked *= *true' --include='*.java' TMessagesProj/src/main/java)
exit "$failed"
