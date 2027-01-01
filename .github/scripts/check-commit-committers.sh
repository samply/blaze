#!/bin/bash
set -euo pipefail

# Checks that every commit in the range from the base commit $1 (exclusive) to
# the head commit $2 was authored by a human and committed by its author.
#
# A commit whose committer isn't its author fails, because the signature of such
# a commit is the signature of its committer, so it doesn't confirm the consent
# of its author. GitHub shows such commits as "Partially verified", but the rule
# requiring signed commits accepts them.
#
# A commit authored or committed by a bot or an AI coding assistant fails,
# because a human has to take responsibility for it. Bots are detected by the
# suffix [bot] GitHub gives to the accounts of its apps. AI coding assistants
# without that suffix have to be listed in is_machine.
#
# Commits created by GitHub itself, like merge commits and web edits, are
# allowed if their author is a human. Renovate is the only bot allowed. Its
# commits are created by GitHub.

base="$1"
head="$2"

github_committer="noreply@github.com"
renovate_author="29139614+renovate[bot]@users.noreply.github.com"
failed=0

# Returns success if the lower-case email $1 or the name $2 belongs to a bot or
# an AI coding assistant.
is_machine() {
  case "$1" in
    *"[bot]@users.noreply.github.com") return 0 ;;
    noreply@anthropic.com) return 0 ;;
    cursoragent@cursor.com) return 0 ;;
    *+copilot@users.noreply.github.com) return 0 ;;
    noreply@openai.com | codex@openai.com) return 0 ;;
  esac
  [[ "$2" == *"[bot]" || "$2" == *"(aider)" ]]
}

while IFS=$'\t' read -r sha author committer author_name committer_name; do
  author="${author,,}"
  committer="${committer,,}"
  if [ "$author" = "$renovate_author" ] && [ "$committer" = "$github_committer" ]; then
    echo "✅ the commit $sha authored by Renovate was committed by GitHub"
  elif is_machine "$author" "$author_name"; then
    echo "🆘 the commit $sha was authored by the bot or AI $author_name <$author>, expected a human"
    failed=1
  elif is_machine "$committer" "$committer_name"; then
    echo "🆘 the commit $sha was committed by the bot or AI $committer_name <$committer>, expected a human"
    failed=1
  elif [ "$committer" = "$github_committer" ] || [ "$author" = "$committer" ]; then
    echo "✅ the commit $sha authored by $author was committed by $committer"
  else
    echo "🆘 the commit $sha authored by $author was committed by $committer, expected its author"
    failed=1
  fi
done < <(git log --format=$'%H\t%ae\t%ce\t%an\t%cn' "$base..$head")

exit "$failed"
