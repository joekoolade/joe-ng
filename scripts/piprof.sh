#!/usr/bin/env bash
#
# Copyright (c) 2026 Joseph Kulig.
#
# This program and the accompanying materials are made available under the
# terms of the Eclipse Public License 2.0 which is available at
# https://www.eclipse.org/legal/epl-2.0/
#
# SPDX-License-Identifier: EPL-2.0
#
# Created: 2026-12-05
#
# Profile a running Pi with the board's own sampler (vm.Prof): every core's 1 ms timer tick records the interrupted
# pc, link register and stack-top word unless the core is idle, and the web server serves them (/prof).
#
# Usage: scripts/piprof.sh start <pi-host> [samplesPerCore]   begin (default 32768 per core)
#        scripts/piprof.sh stop  <pi-host>
#        scripts/piprof.sh fetch <pi-host> <outdir>          then: perl scripts/qprof-tally.pl <outdir> [0 1] [top]
#   INIT (environment): the /etc/init the Pi's image was pushed with (default scripts/push-init, push.sh's default)
#
# fetch rebuilds the image the Pi runs with JOENG_SYMMAP (make image, as push.sh builds it) to name image code, and
# refuses if its build id is not the Pi's; JIT code is named by the board's code map (vm.CodeMap, /prof/codemap). It
# writes <outdir>/stacks.txt and log.txt in scripts/qprof.sh's format, so qprof-tally.pl reads it unchanged (every
# sample's time is 0: there is one window, start to stop).
#
# Why: the QEMU sampler runs on TCG, whose costs are not an A72's -- it put 32% of Json in Nursery.forward, where the
# Pi's /gc counters show minor collections are 3.7% of the run (2026-12-05).
set -eu
CMD=${1:?usage: piprof.sh start|stop|fetch <pi-host> ...}
HOST=${2:?pi host}
URL="http://$HOST"
ROOT=$(cd "$(dirname "$0")/.." && pwd)
case "$CMD" in
start)
    curl -sS -m 20 "$URL/prof?start&n=${3:-0}"
    ;;
stop)
    curl -sS -m 20 "$URL/prof?stop"
    ;;
fetch)
    OUT=${3:?outdir}
    mkdir -p "$OUT"
    INIT=${INIT:-$ROOT/scripts/push-init}
    JOENG_SYMMAP=1 make -C "$ROOT" image IMG="$OUT/image.img" IMAGE_INIT="$INIT" > "$OUT/build.txt" 2>&1 || {
        echo "image build failed: $OUT/build.txt" >&2
        exit 1
    }
    MINE=$(tail -c 16 "$OUT/image.img")
    THEIRS=$(curl -sS -m 10 "$URL/version" | tr -d '\r\n ')
    if [ "$MINE" != "$THEIRS" ]
    then
        echo "build id mismatch: this checkout builds $MINE, $HOST runs $THEIRS -- check out what was pushed" >&2
        exit 1
    fi
    grep -a ' symmap ' "$OUT/build.txt" | awk '{print $2, $3, $4}' > "$OUT/syms.txt"
    curl -sS -m 20 "$URL/prof?stop" > "$OUT/status.txt"
    cat "$OUT/status.txt"
    curl -sS -m 120 "$URL/prof/codemap" > "$OUT/log.txt"
    echo "codemap: $(grep -c '^codemap 0x' "$OUT/log.txt") bodies"
    : > "$OUT/raw.txt"
    FROM=0
    while :
    do
        curl -sS -m 120 "$URL/prof/samples?from=$FROM" > "$OUT/page.txt"
        N=$(grep -c . "$OUT/page.txt" || true)
        [ "$N" -eq 0 ] && break
        cat "$OUT/page.txt" >> "$OUT/raw.txt"
        FROM=$((FROM + N))
    done
    rm -f "$OUT/page.txt"
    echo "samples: $FROM"
    perl -e '
        my ($symf, $raw, $out) = @ARGV;
        my @s;
        open(my $f, "<", $symf) or die "$symf: $!";
        while (<$f>) { my ($a, $b, $n) = split; push @s, [hex($a), hex($b), $n]; }
        @s = sort { $a->[0] <=> $b->[0] } @s;
        my ($codeLo, $codeHi) = ($s[0][0], $s[-1][1]);
        my ($arenaLo, $arenaHi) = (0x4000000, 0x6000000);
        sub name
        {
            my $pc = shift;
            my ($lo, $hi) = (0, $#s);
            while ($lo <= $hi)
            {
                my $m = int(($lo + $hi) / 2);
                if ($pc < $s[$m][0]) { $hi = $m - 1; }
                elsif ($pc >= $s[$m][1]) { $lo = $m + 1; }
                else { return $s[$m][2]; }
            }
            return undef;
        }
        sub label
        {
            my $pc = shift;
            my $n = name($pc);
            return $n if defined $n;
            return sprintf("\@%x", $pc) if $pc >= $arenaLo && $pc < $arenaHi;
            return "<unnamed>";
        }
        open(my $r, "<", $raw) or die "$raw: $!";
        open(my $o, ">", $out) or die "$out: $!";
        while (<$r>)
        {
            my ($core, $pc, $lr, $top) = split;
            next unless defined $top;
            my $t = hex($top);
            my $chain = "";
            if ($t >= $arenaLo && $t < $arenaHi) { $chain = sprintf("\@%x", $t - 4); }
            elsif ($t >= $codeLo && $t < $codeHi) { $chain = name($t - 4) // ""; }
            print $o "0 cpu$core | " . label(hex($pc)) . " | " . label(hex($lr) - 4) . " | $chain\n";
        }
    ' "$OUT/syms.txt" "$OUT/raw.txt" "$OUT/stacks.txt"
    echo "then: perl scripts/qprof-tally.pl $OUT 0 1 30"
    ;;
*)
    echo "usage: piprof.sh start|stop|fetch <pi-host> ..." >&2
    exit 2
    ;;
esac
