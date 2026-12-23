#!/usr/bin/env bash
# Phogram's own code must keep LF line endings: a CRLF file makes every line look changed, so its real changes hide in
# review and every branch that touches it conflicts on merge. .gitattributes normalises these files as they are added;
# this catches a file committed past it.
set -euo pipefail
cd "$(dirname "$0")/../.."
failed=0
while IFS= read -r file; do
  if grep -qU $'\r' "$file"; then
    echo "::error file=$file::has CRLF line endings; Phogram's own code uses LF"
    failed=1
  fi
done < <(git ls-files 'TMessagesProj/src/main/java/org/telegram/cogram/*.java' 'TMessagesProj/src/test/*.java' 'Tools/*.java' 'Tools/*.gradle' \
  '.github/*.yml' '.github/*.sh' '.github/*.py' '.github/*.mjs')
exit "$failed"
