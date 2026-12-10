#!/bin/bash
set -euo pipefail

# Checks that the image contains no files with the setuid or setgid bit, which
# could be used to escalate privileges inside a container.

script_dir="$(dirname "$(readlink -f "$0")")"
. "$script_dir/util.sh"

image="$1"

# The POSIX form of -perm also works with the find of BusyBox.
files="$(docker run --rm --user 0 --entrypoint find "$image" / -xdev -type f \( -perm -4000 -o -perm -2000 \))"

test_empty "list of files with setuid or setgid bit" "$files"
