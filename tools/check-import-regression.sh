#!/usr/bin/env bash
# Use combined stdout and stderr to include macOS driver diagnostics.
set -euo pipefail
if [[ $# != 2 || ! -r "$1" || ! -r "$2" ]]; then
    echo "Usage: $0 import.log reload.log" >&2
    exit 2
fi

awk '
    /Got child change for pos|Watched section has no active node|Inner node child existence is changing to 0|section raced to (into )?save queue/ ||
    /already has a request in flight|Stalled terrain request|Inconsistent terrain request/ ||
    /WARN.*Duplicate terrain request/ ||
    /GLD_TEXTURE_INDEX_2D is unloadable/ ||
    /Critical error occurred in async processor|AssertionError|Voxy saver had an exception|Cannot save unloaded dirty section/ ||
    /DH import wrote .* [1-9][0-9]* sections failed/ {
        print $0
        failed = 1
    }
    FILENAME == ARGV[1] && /\[ImportTest\] PASS/ { passed++ }
    FILENAME == ARGV[1] && /\[ImportTest\] Round .* changed distance/ { changed++ }
    FILENAME == ARGV[1] && /\[ImportTest\] Final terrain hash/ { before = $NF }
    FILENAME == ARGV[2] && /\[ImportTest\] Reloaded terrain hash/ { after = $NF }
    END {
        if (passed != 1 || changed != 4 || !length(before) || !length(after) || before != after) {
            print "Expected four distance changes and matching terrain after restart. Check both logs."
            failed = 1
        }
        exit failed
    }
' "$1" "$2"
echo "Overlapping imports passed. The saved terrain matched after restart."
