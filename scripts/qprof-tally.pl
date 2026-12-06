#!/usr/bin/perl
#
# Copyright (c) 2026 Joseph Kulig.
#
# This program and the accompanying materials are made available under the
# terms of the Eclipse Public License 2.0 which is available at
# https://www.eclipse.org/legal/epl-2.0/
#
# SPDX-License-Identifier: EPL-2.0
#
# Created: 2026-10-28
#
# Summarise a scripts/qprof.sh run: the busy samples' LEAF (self) methods and the methods found anywhere on their
# stacks (INCLUSIVE; an upper bound, since the stack sketch is conservative). The optional window restricts it to
# [fromSec, toSec] -- read the times off <outdir>/log.txt, where each line of program output is timestamped.
#
# With <leafRegex>, it also says WHO is spending the time in those leaves: for each sample whose leaf matches, it
# walks out (LR first, then the stack sketch in order) to the nearest frame that neither matches nor repeats the
# leaf, and counts that frame -- and that frame plus the next distinct one, its likely caller. A leaf like
# `Loader.u1|Loader.u2|utf8EqAt` is spread over every loader lookup; this is what names the lookup.
#
# usage: qprof-tally.pl <outdir> [fromSec toSec] [top] [leafRegex]
use strict;
use warnings;

my ($dir, $from, $to, $top, $leafRe) = @ARGV;
die "usage: qprof-tally.pl <outdir> [fromSec toSec] [top] [leafRegex]\n" unless defined $dir;
$from //= 0;
$to //= 1e9;
$top //= 25;
my (%leaf, %incl, %caller, %pair);
my $n = 0;
my $nLeafRe = 0;

# JIT code: qprof.pl records an arena address as @<hex>; a codemap=1 boot's `codemap <start> <end> <tier> <name>`
# lines (vm/CodeMap) name it "<name> [B|O|C|S]". Without them, or for a pc no line covers, it stays <arena>.
my @cm;
if (open(my $lg, "<", "$dir/log.txt"))
{
    while (<$lg>)
    {
        push @cm, [hex($1), hex($2), "$4 [$3]"] if /codemap 0x([0-9A-Fa-f]+) 0x([0-9A-Fa-f]+) ([BOCS]) (.+)\s*$/;
    }
}
@cm = sort { $a->[0] <=> $b->[0] } @cm;
printf "codemap: %d JIT bodies named\n", scalar(@cm) if @cm;
my %jit;

sub jit
{
    my $tok = shift;
    return $tok unless $tok =~ /^\@([0-9a-f]+)$/;
    return $jit{$tok} if exists $jit{$tok};
    my $pc = hex($1);
    my ($lo, $hi, $best) = (0, $#cm, undef);
    while ($lo <= $hi)
    {
        my $m = int(($lo + $hi) / 2);
        if ($cm[$m][0] <= $pc)
        {
            $best = $m;
            $lo = $m + 1;
        }
        else
        {
            $hi = $m - 1;
        }
    }
    my $name = defined $best && $pc < $cm[$best][1] ? $cm[$best][2] : "<arena>";
    $jit{$tok} = $name;
    return $name;
}

open(my $f, "<", "$dir/stacks.txt") or die "$dir/stacks.txt: $!";
while (<$f>)
{
    chomp;
    my ($head, $pc0, $lr0, $chain0) = split / \| /, $_, 4;
    my $pc = jit($pc0);
    my $lr = jit($lr0);
    my $chain = join(" ; ", map { jit($_) } split(/ ; /, $chain0 // ""));
    my ($t) = split / /, $head;
    next if $t < $from || $t > $to;
    $n += 1;
    $leaf{$pc} += 1;
    my %seen = ($pc => 1, $lr => 1);
    $seen{$_} = 1 for split / ; /, ($chain // "");
    $incl{$_} += 1 for keys %seen;
    next unless defined $leafRe && $pc =~ /$leafRe/;
    $nLeafRe += 1;
    my @out;
    for my $fr ($lr, split(/ ; /, $chain // ""))
    {
        next if $fr =~ /$leafRe/ || $fr eq $pc || (@out && $fr eq $out[-1]);
        push @out, $fr;
        last if @out == 2;
    }
    my $c = $out[0] // "<none>";
    $caller{$c} += 1;
    $pair{$c . "  <-  " . ($out[1] // "<none>")} += 1;
}
die "no busy samples in [$from, $to]\n" unless $n;
printf "busy samples=%d (window %s..%s s)\n--- leaf (self)\n", $n, $from, $to;
my $k = 0;
for my $x (sort { $leaf{$b} <=> $leaf{$a} } keys %leaf)
{
    last if $k++ >= $top;
    printf "%5.1f%%  %s\n", 100 * $leaf{$x} / $n, $x;
}
print "--- inclusive (on stack)\n";
$k = 0;
for my $x (sort { $incl{$b} <=> $incl{$a} } keys %incl)
{
    last if $k++ >= $top;
    printf "%5.1f%%  %s\n", 100 * $incl{$x} / $n, $x;
}
if (defined $leafRe)
{
    printf "--- callers of leaves matching /%s/: %d samples, %.1f%% of busy (%% below is of busy)\n", $leafRe,
        $nLeafRe, 100 * $nLeafRe / $n;
    $k = 0;
    for my $x (sort { $caller{$b} <=> $caller{$a} } keys %caller)
    {
        last if $k++ >= $top;
        printf "%5.1f%%  %s\n", 100 * $caller{$x} / $n, $x;
    }
    print "--- ... with the next frame out\n";
    $k = 0;
    for my $x (sort { $pair{$b} <=> $pair{$a} } keys %pair)
    {
        last if $k++ >= $top;
        printf "%5.1f%%  %s\n", 100 * $pair{$x} / $n, $x;
    }
}
