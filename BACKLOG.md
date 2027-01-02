# joe-ng — backlog

Open work items, highest value first. When one is taken, its result goes in `STATUS.md` as an increment card and
the item leaves this list; new findings that are not fixed on the spot come here.

## Thin locks: what is left (2026-12-29)

- On a Pi the probe passes and SciMark runs (`STATUS.md`, top card), but the cost of a lock there is not measured:
  the 10-12 ns per uncontended lock is an Apple-silicon HVF figure, and there is no before/after on hardware.
- Every idle core, core 0 included now, spins on the counter for 1 ms between asks (`idlePause`) rather than
  sleeping in `wfi`; a post from another core is seen at the next ask. Neither the power nor the latency is measured.
- Still out of line: static synchronized methods (the per-call record, and the opt tier declines them), methods
  that store to local 0, monitor bytecodes in deep-stack Baseline methods, and every recursive enter or exit.
  Count how often each happens (a `/locks` row per reason) before doing any of them.
- The opt tier models an inline lock as a call (`HCALL`): values live across it are kept out of caller-saved
  registers even though the call is rare. **Lock elision is NOT where the distance to HotSpot's Monte Carlo is
  (MEASURED 2026-12-31, `McGap`, a throwaway, virt HVF, ns per random number):** the generator called
  synchronized 13.2, the same body called plain 11.7, the body written into the loop 9.7; HotSpot 0.9 / 0.9 /
  2.7. So the lock is 1.5 ns, the call 2.0, and the body itself 9.7. The optimizing tier's loop for the last
  case was about 80 instructions an iteration. The floating-point part is fixed (2026-12-31, `STATUS.md`: doubles
  in FP registers; 9.7 -> 8.4, SciMark FFT +44%, SOR x2.1). **If-conversion and fcmp-flag branches are done (2027-01-01, `STATUS.md`:
  in-loop 8.0 -> 4.7 on virt; a mispredict pair MEASURED at 12 ns on the Pi).** What is left: the generator is
  `synchronized` and that path is still 11 ns on virt (HotSpot 0.9: it coarsens or elides the lock; here every
  call pays the thin lock's two atomics); `2 * n` recomputed and the poll word reloaded each iteration (no
  loop-invariant hoisting); three array bounds checks, two on the same index; every int result re-extended
  (`sxtw`).
- **An uncontended `synchronized` costs about 44 ns on the Pi (MEASURED 2027-01-01: an exclusive pair is ~20 ns
  on the A72; cheaper acquire/release forms measured no better).** Lock elision now removes it where the object
  never leaves its method (`STATUS.md`). What is left for every other lock: an exit that is one plain store
  would halve it, but is NOT possible with today's header -- the status word also holds the write barrier's
  log bit, which another thread sets by an exclusive pair, and a contender inflates by swapping the word -- so
  it means the lock field in its own 32-bit half and contenders that wait for the owner (Bacon's original
  protocol) or time out (OpenJ9's): the lost-wakeup ground of 2026-12-29 again.
- Lock elision, what it leaves: the host writer does not answer `keepsReceiver`/`unlockedBody` (so `OptDiff`
  never sees an elided body); OSR bodies, `synchronized` blocks and phi-merged objects are not elided; the
  unsynchronized twin of a 97-byte method is still a call (cap 64) while the synchronized one is inlined (160).
- If-conversion, what it leaves: no branch profile (so arms over three instructions stay branches), `tbz`/`tbnz`
  tests, and arms that store to a field or array (needs store sinking).
- Floating point, what is left after direct loads, stores and constants (2027-01-01, `STATUS.md`): a float or
  double argument of a non-inlined call crosses to an x register and back at each end (Baseline's convention;
  changing it means both compilers and the unwinder). SciMark FFT, LU and Sparse did not move with direct
  loads, so their remaining cost is elsewhere (bounds checks and loop overhead are the guess, not measured).
- The copy of a LOCKED young object (`Nursery.copy`) ran once in a `ThinLockProbe` boot; a probe that locks
  objects no frame pins would exercise it properly.

## Interrupts stuck active in the GIC (state at 2026-12-15)

Where the hunt stands; the detail and every measurement are in the two top cards of `STATUS.md`.

- **In the tree as of this change:** the execute-never bits on the device mappings (`Bcm2711Platform.pageBlock`,
  `VirtPlatform.pageBlock`, `VirtPrelude.DEV_ATTR`), the heal (`VMScheduler.irqOrphanCheck`) with its `/threads`
  counters, `watchdog=N`, `endread=1`, `irqtest=1`, the flight record and `demo/GcPage`.
- **State of the Pi.** The card's committed image is `de24cbcfdeb3b24b`, built from main at `e9f27c5` (the
  execute-never bits and the heal; committed 2026-12-15). A cold power-cycle boot of it has not been checked.
- **What is MEASURED.** Without the bits: 24 stuck interrupts in 18 stressed AWFY runs (3 boots), and 19 in 65
  unstressed runs on one boot. With them: 0 in 36 stressed runs (4 boots) and 0 in 51 unstressed runs on one boot
  (1 h 14 min, 0 failed, 0 spurious acknowledges). The reproducer is `/tmp/awfy/upstress.sh` (a looping 41 MB
  staged upload during each run); it is not in the repository.
- **Open: the mechanism is INFERRED.** A speculative instruction fetch from the device window reading the GIC's
  acknowledge register fits, but nothing observed it. A direct test: leave the bits off and unmap only the 2 MiB
  block holding the GIC CPU interface from the instruction side, or move the bits block by block.
- **Open: one trial boot never came up.** At the end of the third boot WITHOUT the bits the board wrote
  `boot: tryboot.txt written, flag set; resetting`, printed nothing more and stayed off the network until it was
  power-cycled. The image it was to start then booted five times in a row. So the reset (`board/bcm2711/Reset`,
  changed in this tree) or the firmware's tryboot is suspect, not that image. Not reproduced.
- **Open: is a longer soak needed?** 51 unstressed runs is short beside the 521-run soak of the heal alone.
- **Open: keep or drop `endread=1`.** It made no measurable difference (30 runs per arm). The heal and its
  counters stay as a backstop either way.
- **Open: about 50,000 spurious acknowledges per stressed run on core 0,** with or without the bits. INFERRED: the
  WiFi interrupt (SPI 158) is masked in its handler while still pending. Harmless so far; not confirmed.
- **Open: serial garbage when the firmware throttles** (81 C: VPU clock 166 -> 133 MHz and the mini-UART baud
  follows). Re-reading the clock on a timer and resetting the divisor would fix it; not started.

## WiFi

- **Key install stalls on slow boots (2026-11-14).** On some boots the firmware leaves ioctls unanswered for ~7 s
  after link-up. Both `WLC_SET_KEY`s then time out at 1.5 s each (~3 s per join; the keys do take effect), and
  the first DHCP discover went unanswered too. Measure with serial and the `/net` "WiFi join" rows. The join
  retry (`Cyw43.associate`, 3 attempts) has never been exercised on the Pi.
- **Firmware went silent at `WLC_SET_SSID` (2026-11-14, low priority).** Reading the MAC and `wpaie` just before
  `WLC_SET_SSID` (after `WLC_UP`) left that ioctl unanswered and no join event for 15 s. Not the tx credit window
  (txSeq 19, txMax 59 measured). Nothing reads there now; unexplained.

## Web server

- **A `/run` stop cannot reach a thread blocked in a JDK call that ignores interrupts (2026-11-14):** the forced
  stage acts at the program's own loop headers (Baseline stop polls), so a thread parked in, say, a socket read
  stops only when the call returns. While such a stop is PENDING, every poll in every run calls into the VM (~30-38
  cycles per loop pass on the Pi, against 1-2 with none pending): a per-task flag the poll could read inline would
  remove that, if a run left blocked like this ever matters.
- **A `/run` longer than ~30 s returns a truncated HTTP response (2026-12-03):** the program runs to the end and the
  /run page shows the full output, but the streamed reply to the uploading client stops early (seen with FrameBench
  under `optdeopt=5`, 38 s: the reply ended after ~31 s). Not measured further.
- **A `/run` thread other than main that calls `System.exit` ends only itself (2026-11-14):** main carries on to its
  own end; the run reports the exit. There is no safe way to stop main from another thread.

## Collector

- **CLOSED 2026-12-04 (STATUS.md "HAVLAK", "STACK OVERFLOW IS AN EXCEPTION NOW"): a 32 KB task stack overflowing
  into the heap; stacks are 256 KB and every JIT prologue checks the limit and throws StackOverflowError.** Original
  report:
  **AWFY Havlak crashes on the Pi, intermittently (2026-12-04, PRE-EXISTING).** Running `benchmarks/awfy.jar`
  through the web server's `/run`, Havlak (run after DeltaBlue, Richards, CD -- with or without Json) died on 3 of
  4 Pi boots, each time differently: a WILD BRANCH to pc 0 (`esr=0x86000007 elr=0`) during a first-call compile
  with `LazyMaps.drain` on the stack (loader lock then held by the dead task, the server silent); a wild branch to
  pc 0 inside `println` with **x19..x29 and fp all ZERO** (the #380 context-corruption signature), whose NESTED
  FAULT report then printed thousands of garbage name bytes (minicom died: the reporter needs a length cap); and an
  NPE in `Heap.zeroPayload` (an allocation zeroing a bad block). NEITHER AWFY GC fix is the cause -- a control
  table: main `0eea8c67` (#689 only) crashed; `6f6dcdfb` (cross-arena spill, #689 escalation OFF) crashed;
  `6c290f36` (both) 1 crash, 1 pass. Before #689 the control cannot reach Havlak (`pin list full` in DeltaBlue).
  Havlak ALONE passed on the Pi 1/1; virt never reproduced it (HVF alone 3/3, HVF and TCG full sequence 1/1 each).
  Suspects: heap/free-list corruption (the zeroPayload NPE) or the SMP switch race (zeroed callee-saved regs).

- **FALSE BLOCK BASE from a data-reference slot, twice (2026-12-02, 2026-12-03).** An EXACT mark of a compiled
  frame's data-reference slot (`StackRoots.markTyped`, type 3, block = word - 16) named a large-region address whose
  status word fits no block: `0x0E063818` (an O4-4b `optguard=0` trial boot, which never came up) and `0x0E05A818`
  (the first boot after flashing O5-1's 556c9d305feb2e65, during the WebServerDemo launch; the guard refused it,
  `/gc` read 2, and the boot carried on). Same low bits, so likely one site holding an interior pointer. Not
  reproduced in 8 further boots (plain and after a flash). The report now also prints the slot, the word and the
  frame being walked ("the data-reference slot at ... walking the frame that returns to ..."): the next sighting
  names the method.
- **Baseline's throw block holds the new exception in a slot its GC map may not type (found 2026-11-30, O4-1a).** An
  implicit throw (`throwImplicit`, and `throwStored`'s CAPTURE_TRACE call) resets the operand stack to 0 and pushes
  the exception there, but the reference map at those calls is the BYTECODE's state at that bci, so slot 0 is a
  reference only when the bytecode's own stack happens to hold one there. `VMUnwind.captureTrace` allocates (a
  backtrace array when the stack is deeper than 8 frames), and a nursery collection then moves a young exception
  and leaves Baseline throwing the stale address. Found by `OptDiff`'s checks mode: the opt tier keeps the
  exception typed and the simulated collector moved it, Baseline's not (`String.length()` -- the slot under the
  throw holds an int). Rare (a deep implicit throw that triggers a collection), and unconfirmed on hardware. Fix:
  map the throw block's slot 0 as a reference at its calls, or keep the exception in a typed home.
- **One unexplained heap corruption in a full virt run of the O2-4a branch (2026-11-27).** POSSIBLY the write barrier that
  was a call (fixed 2026-11-30, STATUS "the 256 KB nursery corruption"): an old->young store whose barrier's first
  call compiled lazily, with a minor collection inside -- unverified, since this never reproduced. Run 1 of 7: batch4 printed
  a memory dump in place of `NurseryFillProbe`'s text and `MethodHandleProbe` reported `GCVERIFY: an exact word names a
  FREE block` (status 0x4, a nursery FILLER), and `demo/RunProbe` hung after run #27. Not reproduced by:
  6 more full runs; 28 parallel stress boots of the failing batch; the full list with `gcnursery=2`, with a 1 MiB
  nursery, and with both -- each clean on the branch AND on main. Main was also clean in 2 more default runs. Compare
  the RunProbe corruption under `gcroots=0` above: a preempted task is scanned conservatively in every run.

- **The longest pause is now a FULL collection (2026-11-26, frames/GC arc S7-5).** With the nursery at 8 MiB the
  longest minor is ~12 ms on the Pi, but a full collection still pauses ~100 ms (10 per FrameBench session),
  tracing ~57 MB live. The next pause win is there: a cheaper full trace (Baseline has no inlining, so the per-slot
  calls in the mark loop are the likely cost -- split it with a phase timer first), or fewer full collections.
- **A nursery larger than 8 MiB per core (2026-11-26, S7-5).** The Pi sweep improved at every step (2 -> 4 -> 8 MiB:
  minor-only pauses summed 296 -> 187 -> 107 ms; 11 -> 11 -> 10 full collections), so larger may still help. 8 MiB
  is `Nursery.SLOT_MAX`, the reserved slot; the crossing map, copy worklist and pin list sit directly above
  (`CROSS = END`), so growing it means moving them, and the LOG/SLOT bitmap spans must still cover what they log.
- **Survivor aging is untried (2026-11-26, S7-5).** Every object alive at a minor is promoted. A minor's cost is what
  survives (the longest minor fell 34 -> 12 ms going 4 -> 8 MiB, inferred to be FrameBench structures dying before
  the next minor), so keeping survivors young for one more minor may cut promotion and full collections. Measure
  promoted bytes per minor before building it.
- **The copy worklist halts when full (2026-11-26, S7-5).** `Nursery.push` stops the board with
  `nursery: copy worklist full` past 512k pending entries (4 MiB at `WORK`). Reaching it needs that many young
  survivors queued at once (e.g. one young `Object[]` naming 512k young objects across the four nurseries) -- not
  seen, but a program can build it. Spill or grow instead of halting.
- **The drain's per-object cost (2026-11-26, S7-4d'''').** After `copyWords` and the lean allocation, the drain is
  still the bulk of a minor: each copy's slot scan (`scanSlots` per object) and the forwarding-word write. The
  optimizing compiler (inlining) is the general fix; a block-copy-then-scan-range pass is the local one.
- **Write-barrier slow path out of line (2026-11-25, S7-4d''').** The compiled barrier is 10 words inline at every
  reference store (ldxr/orr/stxr loop). Moving the log path out of line shrinks code; measure code arena size and
  FrameBench before and after.
- **(DONE in O4-1b, 2026-11-30: JIT maps are allocated mature -- they never move; a stale FrameMaps cache entry made the
  minor walk frames by the wrong map. See STATUS.md.)**
- **`gcpromote=1` is a dead A/B switch (2026-11-26).** S7-4c measured that skipping the general free list for copies
  costs a full collection; S7-4d'''' kept the default order on the lean path. Remove the switch and its branch.
- **SslEngineProbe exceeds the 900 s cap in the 64 KB VERIFY arm at `-j 4` (2026-11-25, low).** 12,793 collections;
  alone it passes in 377 s. A harness cap, not a VM failure -- give that arm a longer cap or run it solo.
- **Virt read FrameBench ~9% slower at an 8 MiB nursery (2026-11-26, low, QEMU only).** 105 vs 96 ms over two boots;
  the Pi shows no difference. Unexplained; only matters if virt becomes a throughput instrument.

- **Memory corruption in `demo/RunProbe` under `gcroots=0` (found 2026-11-22, frames/GC arc S6d-3).** With the
  conservative stack-root scan, RunProbe dies right after its stop-poll bench while a stop is pending: on `main`
  (`d7d8054`) 3 of 3 boots -- a wild branch to a pc made of two instruction words (`0xAA0003E99402A878`), or QEMU's
  `Guest moved used index` (the virtio-net used ring overwritten) and a hang. Every other probe passes under
  `gcroots=0`, and RunProbe passes under every other arm. Never seen before because no increment since S5 ran a
  `gcroots=0` arm. Unexplained; it is the A/B switch, not the default.
- **DONE in frames/GC arc S5a (2026-11-21): cores 1-3's arenas are collected,** and any core collects when its arena
  is full (STATUS.md). Kept below as the record of what it cost before.
- **(Was:) Cores 1-3's arenas are never collected (2026-11-14).** They are root-scanned whole: pauses grow from 0.5 to
  2.4 s over a session (root scan 92 -> 972 ms), they grow ~12.7 MB per boot upload, and they halt with "heap OOM"
  at 64 MB. A long pause can outlast a socket read timeout (`507 ... Read timed out`). The biggest remaining
  upload limit. It is also the WHOLE cause of the late ACKs: every ACK that waited >= 100 ms in the transmit
  queue spanned a collection (36 of 36 over four uploads; `/net` "WiFi tx waits >= 100 ms across a collection"),
  and those waits pass the sender's retransmit timeout (`TcpExt DupData` 1-49 per upload). The collection attempt
  (a second bitmap at `0x1E00_0000`, per-core sweeps) passed QEMU but hung the Pi twice and was dropped -- QEMU
  gives launched programs no timer ticks, so it cannot validate this; every trial needs serial.
- **A heap OOM on cores 1-3 wedges the board instead of throwing (2026-11-19).** demo/FrameBench via `/run`
  (task 5, core 3, ~50 MB of garbage) printed `heap OOM` while task 5 held the loader lock in a first-call compile
  (`ctx~java/math/BigInteger`); core 0's next collection then hit `GC: STW TIMEOUT -- unparked core 3 task 5 ...
  loaderOwner=5 (collection SKIPPED)`, the loader lock stayed held (`held 606408ms`, owner RUNNABLE), and the
  board stopped answering ping. Same root as the item above; the failure mode is the separate bug: an OOM should
  throw `OutOfMemoryError` in the allocating task, not leave it spinning with the loader lock.
  **2026-12-24: the allocator throws now** (STATUS). NOT MEASURED on cores 1-3: on QEMU virt every failed request
  of OomProbe, its threads' included, printed `on core 0`; this FrameBench case on the Pi is the check still owed.
- **`OutOfMemoryError`, what is left (2026-12-24).** (1) Cores 1-3, above. (2) The VM's own allocations throw too:
  a loader or compiler allocation that fails unwinds through code that was written for a halt; the compile entries
  back out (2026-12-21) but class loading mid-way was not looked at. (3) A direct allocation fails when ITS core's
  arena is full even if another core's has room (a promotion may cross arenas, an allocation may not). (4) The
  nurseries close while the mature heap has less free than all four nurseries (32 MB), so the last 32 MB is used
  without a young generation; nothing measures how slow that is. (5) A full collection whose own first phase finds
  the mature heap too full for the nurseries' survivors can still end in `nursery: pin list full` (a halt): the
  guarantee is checked after each collection, and mature allocations between two checks can eat the room.
  (6) The spare error is one shared object; its stack trace is whatever the last throw left.
- **A full core-0 heap leaves core 0 ~2.5x slower until reboot (2026-11-21, pre-existing).** With the volume trigger
  off (`gcvolume=0` in `/etc/init`, or `Heap.GC_TRIGGER_BYTES = 0` on main), core 0's heap fills before each
  collection (~55 MB live after) and, from about the third to fifth such collection, FrameBench via `/run` runs every
  kernel ~2.5x slower -- fib included, which allocates nothing -- for the rest of the boot. MEASURED on main (run 7 of
  9, after collection 5) and on S5a (5 of 5 boots). NOT the clock: the firmware reports 1,500 MHz, 64-68 C and
  throttle flags 0 (`/threads`). Not an interrupt storm (tick rate and the RX task's busy time unchanged), not a code
  sweep (0 bytes swept), not a stats page. The default 16 MB trigger never fills the heap, so it does not appear
  there (5 runs per boot, 540-560 ms). Unexplained.
- **Large region fragments to a halt under `gcvolume=0` with JIT maps on (2026-11-21, S5).** Core 0's 64 MiB large
  region holds 37-42 MB live and refuses a 1-4 MiB request with ~22 MB free in pieces -> `large region OOM`
  (regression batch ReflectUndenyProbe..SecretKeyFactoryProbe; fails with conservative roots + maps too, not on main
  without maps). The small heap was as fragmented when tried as a fallback. Non-moving collector; S7 compaction is
  the real fix. Also: what is the ~37 MB live (two image TIBs, ~45 blocks of ~320 KB and ~100 of ~132 KB)? Same
  question as the item below.
  **2026-12-24: no longer a halt.** A large request the region cannot place after a collection is served from
  core 0's small arena (STATUS). The region is still non-moving and still fragments; `largelog=1` in /etc/init
  prints its state at each such request, `largelog=2` every block with its type. Part of the old question is
  answered: the ~100 blocks of ~132 KB were `Deflater` tables nobody ended (fixed, STATUS). A heap that is really
  full throws `OutOfMemoryError` since 2026-12-24 (above). Still open: what the 8 blocks of 2 MB `long[]` and 10 of 1 MB `int[]` seen in the same dump
  are (not looked at); whether anything else keyed by a "native address" keeps objects in a static table the way
  `MetalZStreams` did (`grep` for other handle tables not done); and **`java.lang.ref.Cleaner` never runs on
  collection** (the overlay cleans only on an explicit `clean()`), so any stock class that leans on it for
  memory leaks the same way.
- **Pi did not come back from a soft `/reboot` once (2026-11-21).** The `gcroots=0` S5 image hung on 1 of 4
  reboots (no ping until power-cycled; no serial captured). Not attributed; capture serial next time. (The 600 MHz
  cold boot seen beside it was the firmware dropping an ARM clock nobody asked for -- fixed 2026-11-30, STATUS.md;
  still to confirm: a boot straight after a POWER CYCLE reads 1,500 on /threads.)
  Second sighting 2026-12-19: a `push.sh` trial reset (`/reboot?tryboot=1`) from build `f4e6fee8ba7d8a9d`, watchdog
  on. The serial capture ends at `boot: tryboot.txt written, flag set; resetting`: not one line from the next boot,
  no ping, a power cycle brought back the committed image. The silence starts before the image prints, so the
  watchdog and flight record cannot see it; whether the firmware or our first instructions stopped is not known.
  Third sighting 2026-12-21: a committed `push.sh` of main `eb2956e`, same last line, power cycle, the re-push
  worked. Three sightings and no reproduction: a loop of trial reboots with serial captured is the next step.
- **The suite stopped silently once (2026-12-20).** Mid-suite on a trial of `verify-protected-final`: no trap, no
  watchdog line, no answer until a power cycle; not seen again in the runs since (one attempt to reproduce). The
  capture was kept as `/tmp/awfy/pf-hang.cap`, and macOS has since purged files from that directory: check it
  is still there before counting on it. Needs a soak (the suite in a loop, serial captured, `hangdump=`).
- **A kernel PUT answered `507 writing kernel8.img.new failed: Read timed out` once (2026-12-21).** Nothing was
  changed on the card and the retry worked. Not investigated; the collector item above names long pauses as one
  way to outlast a socket read.
- **A kernel PUT can stall outright (2026-11-30, twice).** The 40 MB `kernel8.img.new` upload got 0 bytes back
  (curl timeout after 1,054 s once; the console stuck at `web: #2 1` the second time) and the Pi stopped
  answering until power-cycled. The clock at the time was not read (possibly the 600 MHz state, fixed since). Separately, a
  push at 1,500 MHz took 151 s (263 KB/s) where the next took 22 s. Capture serial and /threads on the next one.
- **41.5 MB live in the large-object region during an upload (2026-11-14).** Of ~60 MB live; the trace takes a
  steady ~413 ms. Unexplained -- measure what holds it before changing anything.

## QEMU targets with Ethernet

Upstream QEMU's `raspi4b` has no network (no GENET, no PCIe; USB never enumerates, so `usb-net` fails too), so
networking cannot be tested under emulation today. Candidate machines with a working NIC (2026-11-18):

- **`virt` with `-cpu cortex-a72`.** Closest to the Pi 4: same core, GICv2 (`gic-version=2`, like the GIC-400),
  PL011 UART (at `0x0900_0000` instead of `0xFE20_1000`), generic timer. Network is `virtio-net-device` on
  virtio-mmio, so no PCIe driver is needed. RAM starts at `0x4000_0000`, so this needs a board layer for the
  memory map and device addresses.
- **`xlnx-zcu102`.** Cortex-A53 with the Cadence GEM Ethernet: a real SoC NIC model, but Xilinx-specific.
- **`sbsa-ref`.** Server-style board, e1000e NIC on PCIe; needs PCIe enumeration plus an e1000e driver.

## Boards

- **An Intel (x86-64) board (2026-11-19).** The platform arc (P1-P7, PRs #595-#602) put every board-specific piece
  behind `board.Platform.OPS` and the platform constants, so a new board is a new platform class plus a writer
  start-up routine. x86-64 is the larger step, because more than the board changes: the VM and compiler are
  AArch64 throughout. It needs an x86-64 encoder and Baseline back end, a `compiler.Target` beyond the generic
  timer choice, a start-up routine (long mode and page tables from a multiboot or UEFI hand-off), the local APIC
  and IOAPIC behind `board.Irq`, a 16550 console behind `board.Uart`, the APIC or HPET timer, SIPI secondary start
  behind `startSecondaries`, and virtio-net over PCI for `net.Link`. Start under QEMU `q35`.

## Optimizing compiler

- **The stop poll costs a stoppable program ~10% in tight loops (2027-01-02).** SciMark on virt: Sparse 811 /
  FFT 815 / LU 955 run as `main=`, 706 / 745 / 820 through `/run` (one boot each; the web server is also up in
  the second, so part may be that). Each loop header loads `Heap.STOP_CELL` and branches over a block laid
  out in line, next to the yieldpoint doing the same with its own cell. Options: one load and branch for both
  (a pending stop also raises the yield request, and the yield slow path then asks `stopPoll`) -- needs the
  request to stay raised until the stopped task itself polls; or lay both slow blocks out of line.
- **OptDiff and the probes missed the two-return inline shape under if-conversion (2027-01-02, fixed).** Worth
  a pass over the other opt passes for the same assumption ("a join without a phi merges nothing"): the
  inliner's result register has one definition per return.

**Waits for the memory-frame / precise-GC arc (PLAN.md, decided 2026-11-19), which comes first.** A phased plan for an optimizing tier above Baseline (2026-11-19). There is no interpreter, so Baseline is both the
deoptimization target and the test oracle.

- **O1: an SSA IR that round-trips.** Bytecode -> SSA over a basic-block CFG, naive scheduling, linear-scan
  allocation, emission through Baseline's assembler; no optimizations yet. Opt code must behave exactly like
  Baseline. The hard part is what it must produce: GC reference maps at every safepoint, exception tables, bci maps
  and deopt framestates. Run an IR verifier after every phase, in the writer on the host JVM.
- **O2: local cleanups and AArch64 lowering.** Canonicalize/fold, GVN, DCE; shifts folded into operands, scaled
  addressing (`[base, idx, lsl #3]`), `CBZ`/`CBNZ`/`TBZ`, `MADD`, `CSEL` for simple diamonds. The A72 is out of
  order, so register allocation and removing loads and checks matter more than instruction scheduling.
- **O4: profiling and speculation.** Invocation and back-edge counters in Baseline code trigger recompiles; receiver
  type profiles at `invokevirtual`/`invokeinterface`; CHA devirtualization that registers dependencies, so runtime
  class loading invalidates the right methods; deopt by OSR into a Baseline frame. Compile synchronously at the
  threshold first; a compiler thread on another core can come later.
- **O5: heavier optimizations.** Implicit null checks (leave page 0 unmapped; the data-abort handler maps the
  faulting PC to a bci and throws `NullPointerException`), bounds-check elimination by dominance and range analysis,
  escape analysis with scalar replacement, loop-invariant code motion, then loop peeling.

Constraints that hold across all phases:

- **Deopt.** The Baseline frame layout (locals and stack slots at fixed FP offsets) is the canonical frame. Baseline
  emits a bci -> PC map for every method and can be entered at any bci; deopt builds a Baseline frame from the
  framestate and branches to that PC.
- **VM-internal code.** Methods that must not be interrupted or allocate get no added polls or allocations and are
  never inlined into code that breaks their rules. Magic intrinsics are pinned nodes, never floated or removed as
  dead. `DMB`/`DSB`/`ISB` are full fences: no load or store moves across them, and GVN does not merge loads across
  them.
- **Code install.** `DC CVAU` -> `DSB ISH` -> `IC IVAU` -> `DSB ISH` -> `ISB`, on all four cores. Callers go through
  a per-method entry slot, so installing and invalidating opt code is one store plus a barrier, with no code
  patching.
- **Testing.** Run methods under both tiers and compare results and serial output. Boot-image stress modes:
  opt-compile everything, inline randomly with a seed, deopt at every safepoint. A boot image whose runtime,
  compiler and collector were opt-compiled by the writer is the end-to-end test.

- **Hot recompile follow-ups (O4-2c, 2026-12-01).** (1) FrameBench `fib(32)` after its recompile is BIMODAL across
  boots with the same 59 recompiles: 49.3 ms in one (= forced `optjit=1`), 57.3 in another -- unexplained; code
  placement or alignment is the first thing to measure. (2) The recompile is synchronous under the loader lock, so
  the program pays for what it warms (define 388 -> 395-404 ms at the default threshold): HotSpot's background
  compilation (a compiler task on another core, the Baseline body running meanwhile) is the structural fix.
  (3) The registry (`rgTab.buf`), TIB slots and baked BLs still name the Baseline entry and pay its B; only the lazy
  holders are redirected. (4) A recompiled method keeps its Baseline body's code alive; nothing frees either.

- **`optjit=1` freezes unprofiled code: AWFY 3.3% SLOWER with `OPT=all` + `optjit=1` (2026-12-04).** Pi, two runs
  each, vs the default (Baseline first, hot recompile): Json -15.7% (its JDK code is opt in the image), but Richards
  +35.9%, Towers +21.0%, List +15.0%, NBody +7.4% -- the same in every iteration, so not warm-up. The board's
  counters: 13 hot recompiles (default: 326), 0 receiver-guarded and 0 CHA inlines (default: 11 and 64). A body the
  opt tier compiles FIRST has no profile, and many classes are not loaded yet, so virtual calls stay calls; it is
  never counted, so never recompiled with the profile. Candidate: give first-compiled opt bodies a counter so they
  recompile when hot (HotSpot's tier 3 -> 4). Then re-measure whether fully-on should be the default.
- **Opt-tier candidates after O4-5 (2026-12-02; background compilation and implicit null checks (O5-1) taken
  first).** In value order: (1) **Implicit receiver checks** -- O5-1 leaves an invoke's receiver check explicit
  (the block after it does not start with a load through the receiver, so `implicitFits` declines it). (2)
  **Deopt leftovers** -- D1, D2 and D3 (OSR) are in (O5-2). OSR open: which loops the Pi replaces (6 per boot,
  unnamed) and why FrameBench wanders with `optosr=0`; OSR only at a header with an empty stack (Baseline counts only
  there); a method the tier declines (an invokedynamic, a monitor, synchronized) has no OSR body. Open: resume bodies and bodies made not entrant are pinned for
  ever (one resume body per trap site hit); monitors/unboxed state are declined; the no-speculation list is a linear
  scan; a receiver profile is not reset when its body is made not entrant (the list stands in for it). **One unexplained `cha=0`** -- DeoptGuardProbe's first
  run inlined none of its CHA sites (guarded=4, cha=0); four later runs of the same source give cha=2, and the minimal
  ChaInheritProbe inlines an inherited method fine. Not reproduced; `chnoclass=`/`chnoentry=` in the optjit report now
  name chaBody's two silent early returns if it recurs. (First recorded here as "selectFrom skips an uninitialized
  superclass" -- wrong: a class with no `<clinit>` is ST_INITIALIZED at load.) (3) **OSR** -- enter opt code at a loop header from a running Baseline frame
  (long-running `main` loops). (4) **CHA query scan** -- `ChaDeps.overriddenBelow` scans every
  registered class (3.4 ms per Pi FrameBench boot); a per-class subclass list removes it. (5) **Cross-core patch
  visibility** -- a patch point (O4-5) or entry patch (O4-2b) reaches another core at its next context
  synchronization; HotSpot does a handshake.

- **Hot code size limits inlining (2026-12-06, measured with `vm/Pmu` #707).** Json at inline cap 64 (vs 35)
  retires 2% fewer instructions but takes 24% more cycles: L1I refills x5.6 (96 M -> 538 M), mispredicts x3, iTLB
  refills x19. Inlined bodies grow past the A72's 48 KB I-cache (`isDigit` 15 KB, `readArray` 20 KB, mostly cold).
  Smaller inlined type tests (#708) and shared throw paths for NPE/AIOOBE (2026-12-06) were taken first; the rest:
  (1) **More shared throw paths** -- the other implicit exceptions (ArithmeticException, ClassCastException,
  ArrayStoreException, NegativeArraySize, the indexed AIOOBE message) still build a ~14-word block per check, and
  a check inside its own method's try keeps the inline delivery.
  (2) **A size-aware inlining budget -- TRIED 2026-12-16, no benefit, not kept.** A caller-size budget of 300 or
  800 machine instructions (declining 77 and 27 callees over 35 bytes per boot) did no better than a cap of 64 with
  no budget on any benchmark, and Json's cost at 64 was already gone (-4% to 0%). The cap is 64 now (STATUS,
  "THE INLINER LOOKS AT THE HIERARCHY INSIDE INLINED CALLEES"). Open from that work: Sieve is 5% slower with the new
  defaults in both comparisons and nobody has looked at why.
  **A cap above 64, MEASURED 2026-12-16 on the Pi (main `25eea9f`, AWFY steady state, two boots per arm, against
  64):** `optinlinemax=` 100: nothing moves (-0.1%). 150: Bounce -24%, Json +19%, mean -0.5%. 325: Bounce -25%,
  Json +20%, mean -1.4%. Time recompiling per boot 2.6 -> 4.9 / 5.6 / 5.9 s. Raised at the hot method's own
  sites only (`optinlinetop=`): 150: Bounce -22%, Json +12%, mean -0.6%; 325: Bounce -22%, Json -1%, mean
  -1.2%, recompiling 4.4 s. Json is worse at top 150 than at top 325 in both boots of each, which is NOT
  explained. Defaults left alone. The lead is Bounce: one callee of 101-150 bytes is worth 22% there
  (`optinlinelog=1` will name it); Json's cost at 150 is presumably the code-size effect of item (2) again
  (inferred, not measured this time).
  (3) **Live-range splitting in `LinearScan`** -- intervals are hulls in layout order, so `ColdLayout` cannot move
  a throw block past its values' last hot use without lengthening their intervals (unbounded: Json 1.86 -> 1.74 s
  but Permute +13.5%, geomean +0.6%). With splitting, the unbounded layout costs no registers. The largest change.
- **Pretenuring: what is left after the fast old allocation (2026-12-07).** Pretenuring by Type is opt-in
  (`gcpretenure=1`). The tenured buffer (STATUS "PRETENURED NEWS BUMP A PER-CORE TENURED BUFFER") took Havlak from
  30.3 to 26.7 s, against 25.9 s without pretenuring. What still costs: the remembered set (3.39 -> 4.34 s: a
  pretenured object is logged by its constructor's stores of young references and scanned whole until they are
  promoted) and more full collections: #715 without pretenuring 37 and 37, with it 38 (slow path), 41, 41 -- real,
  not noise. NOT the whole-block refills: capping a refill at 32 KiB (the rest back to the free list, so promotions
  could use it) left 41 collections and cost 287 -> 18,880 refills, Havlak 27.1 s (MEASURED 2026-12-07, reverted).
  Next: count WHY each full collection fires (volume trigger vs promotion failure) and what fed allocSinceGc
  (promotion buffers vs tenured buffers vs allocLocked bumps), with and without pretenuring. Then per-site tracking for the mixed Types (`Object[]`,
  `Vector`).
- **Allocation-site pretenuring (2026-12-07).** AWFY Havlak promotes 1.46 GB per run in 29.8 M copies whatever the
  nursery size (8/16/32 MiB per core: 408/215/115 minors, same bytes promoted; STATUS "MINOR COLLECTIONS"): its
  graph lives for a whole iteration, so the nursery only adds a copy, plus the remembered-set scans of the arrays
  that hold young objects. HotSpot's answer is per-site survival statistics and allocating a site's objects old once
  most survive. Here: a site id per `new` in opt code (or per Baseline call site), a promoted-bytes counter per site
  at minor collections, and an old-space allocation path for a site past a threshold. Measure Havlak's minor pauses
  (8.5 s of ~26 s) and full collections (7.4 s) before and after.
- **Full collections on a secondary core (2026-12-07).** Havlak on core 1-3 runs ~37 full collections per run at
  ~200-250 ms each (~77 MB live): its arena is 64 MiB (`Heap.ARENA_SLOT`) against core 0's 192 MiB, and a full
  arena collects whatever the volume trigger says (`gcvolume=128` only took it to 24). Options: larger secondary
  arenas (the log bitmap covers below `LOG_SPAN` = 0x1E00_0000, so this moves the map), promotion into core 0's
  arena before the secondary's fills, or a faster mark (each full collection re-marks the same ~77 MB).
  MEASURED 2026-12-19 with the reason counters (`/gc/why`, STATUS): 8 of Havlak's 10 full collections in a suite
  run start because the arena of the core it runs on could not serve a request (the last one 20,504 bytes), 2
  because a minor's promotions passed the volume trigger.
  Sending a minor's copies to core 0's arena first was MEASURED the same day and does not help (27 full collections
  in two suite runs against 29 and 30; Havlak unchanged; STATUS): the limit is total free mature space, ~250 MB
  against ~147 MB consumed per Havlak iteration. What is left is a larger mature heap: larger secondary slots mean
  moving `LOG_SPAN`, the log/slot/summary bitmaps, the crossing map's span and the nurseries above them.
  DONE 2026-12-19: the slots are 128 MiB (STATUS): 18-19 full collections in two suite runs against 29-32, geomean
  -0.9%. What starts the rest is a minor's promotions passing the 16 MB volume trigger; `gcvolume` and by-class
  pretenuring are both worth re-measuring on this layout.
- **Raw copies held across an allocation (found in O4-3a, 2026-12-01).** `long x = ref.toLong(); // a raw copy;
  ref keeps the block alive` keeps the block alive but not its ADDRESS: if anything between allocates, a minor
  collection moves a young object and the raw copy names the old one. Two were live bugs (`RuntimeEntrypoints.newExc`,
  `StackTrace.buildTrace`) and are fixed; `Loader` ~9235 and ~15 in `SelfBuild` keep the pattern -- audit each for
  an allocation between the copy and its last use.
- **One nursery corruption under `optjit=1` (2026-12-01).** A solo boot of `JitInlineTraceProbe` with `optjit=1`
  stopped with `nursery: a block with a bad size @0x0000000020000003` and hung (log:
  /tmp/joeng-regress/20261201-075744-32784). Built before the Throwable-sentinel fix; not reproduced in 3 solo boots
  and every batch after it. The odd address (+3) is the first thing to explain if it recurs.

## Class loading

- **Bytecode verification (2026-12-12; increment 1 done 2026-12-19, increment 2 done 2026-12-20, see STATUS.md).**
  The JVMS 4.10.1 type checker runs before the first compile of any class loaded at run time and throws
  `VerifyError`; a class older than version 50 is verified by type inference (4.10.2) instead. Still open, in the
  order that matters for the protection `PLAN.md` 3 asks of it:
  - **`jsr`/`ret` are verified (2026-12-21) but not compiled**, so the loader refuses a class that uses one,
    sound or not.
  - **A bytecode the compiler cannot compile throws `InternalError` (2026-12-21; it hung the board).** Still
    open: `Relocator`'s out-of-range branch at patch time still halts (it prints `Halting.` now); the
    two-pass compile path (`singleCompile` off, or a compile that fell back) was not exercised with a failure;
    a class whose initializer fails this way is left the way the loader leaves any failed initializer, which
    was not compared with HotSpot's `NoClassDefFoundError` on later use. `multianewarray` of more than 4
    dimensions is the one refusal javac output can reach.
  - **A direct call must not depend on the parse cache (2026-12-24, STATUS).** Fixed for `blobDeclares`. The
    control is cheap: `--init-extra 'parsecache=64' --batch SecurityStockProbe JarVerifyProbe` fails on the old
    resolver. The whole regression passes at `parsecache=64`; nothing runs it that way regularly, and `probes.txt`
    cannot give one probe its own /etc/init line. The cache holds 2,048 blobs and a miss re-parses: what that costs
    past 2,048 classes was not measured.
  - **Inference time is bounded (2026-12-20, `MAX_INFER_PASSES` = 64 walks from one frame; real classes need
    3).** A crafted 64 KB class went from 13.97 s to a refusal in 0.32 s on the Pi. Still open: the cost of ONE
    pass is unbounded beyond the class-file limits (code length times the handlers covering each instruction),
    in the type checker too; not measured.
  - **The class-level rules (final, sealed, supertype kind and access) are applied at run time to classes
    that arrive at run time only**, with `verify=0` too (2026-12-21); the image's own classes get them on the
    host from `make test`'s corpus run. Modules are not looked at: HotSpot also refuses a sealed class's
    subclass in another module and a superclass in a package not exported to the subclass. Whether the linker
    checks member access (private, package-private) at all: not looked at.
  - **The protected check does not look in superinterfaces for a field.** HotSpot's field lookup tries a
    class's superinterfaces before its superclass; here only superclasses are walked. A difference needs an
    interface constant and a protected superclass field of the same name and type. Not built, not measured.
  - **Where the error surfaces.** At the first compile of a method of the class, not at link.
  - **`ClassVerify.stat*` on a stats page.**
  - **The class parser** accepts malformed line-number and other debug tables that HotSpot answers
    `ClassFormatError` to (seen as verdict differences when mutating whole Code attributes).

## PretenureProbe: `large region OOM` under load (2026-12-17) -- CLOSED 2026-12-24

- It was the large region refusing the probe's own growing `ArrayList` (requests of 6.3 MB and 14.2 MB with
  18 MB free in 65 pieces, largest 4.7 MB; MEASURED in regression batch 7). Such a request is served from the
  small arena now (STATUS 2026-12-24). The 60-boots-under-load measurement was not repeated.

## USB boot (2026-12-27, branch `usb-boot`)

- **Hubs, the rest.** USB 2 hubs work on virt (full speed) and on the Pi's on-board high-speed hub. Not written: USB 3 hubs (descriptor 0x2A, SET_HUB_DEPTH, their port status
  layout). Not measured: a full-speed device behind a high-speed hub, a hub behind a hub.
- **Interrupts, the rest.** Waits sleep on the INTx interrupt now (STATUS, 2026-12-28). Not done: MSI through
  the bridge (`pcie-brcmstb.c`, SPI 148); the SD driver (`Emmc`) still spins. (CPU freed: measured, STATUS.)
- **Hub port that did not enable (2026-12-28).** One Pi boot read status 0x110511 after the port reset and lost
  `/boot` for the boot. Ports are reset up to 5 times now; the cause was not found and the failure not
  reproduced. If `usb: hub port N reset K left it disabled` shows in a capture, that is it: keep the statuses.
  Still open: the mount is not tried again later in the boot, and a device that fails AFTER its port enabled
  (descriptor reads) gets no second reset.
- **Not handled:** a stick inserted after first use or removed while running; GPT; 4 KiB sectors; more than one
  stick; READ/WRITE (16) past 2 TiB.
- **`SelfBuild`'s raw sector writes** (sector 1, LBA 4096) would land on the stick if that retired demo were
  ever turned on with a stick as the block device.
- **`Emmc`'s array transfers** hand a Java array's address to a polled transfer that can be preempted; the USB
  path copies with no yieldpoint (`UsbCopy`). Not seen to fail; not examined.

## Housekeeping (2026-12-24)

- `/tmp/awfy` holds scratch from many arcs; macOS purged part of it (the trial-push and suite-runner scripts and
  the suite's programs went), and a bulk delete from the agent was refused. The Pi suite ("14 of 14") cannot be
  run until its runner and programs are rebuilt.
- Merged branches still on GitHub: `verify-sealed-jsr`, `jit-fail-throws`. About 147 merged local branches.

## Runtime checks in image code

- **STATE 2026-12-17: the VALUE checks below (null, bounds, divide by zero, negative size) are ON for all image
  code except `magic.Uninterruptible` classes; the two TYPE checks (array store, throwing `checkcast`) are on only
  for the stock java/jdk/sun classes** (STATUS "THE VM'S OWN IMAGE CODE CARRIES THE NULL, BOUNDS, DIVIDE AND SIZE
  CHECKS"). Still to do: (1) **the type checks in the VM's own code**: a string literal there is a `byte[]`
  (`WriterSymbols.string`), so a literal stored into a `String[]` fails the store check; they need real String
  literals in VM code, or a check that knows the convention. (2) **The 592 methods of `Uninterruptible` classes**
  (232 KB: scheduler, collector, allocator, interrupt path): a throw there allocates inside what it belongs to;
  they would need a halt-with-report instead of a throw. (3) **The size of a check**: every check carried its own
  throw block (`Baseline.throwImplicit`: allocate, handler search, unwind), which is what doubled the image's code
  (+1.74 MB). PART DONE 2026-12-17 (STATUS, shared throw paths): a null or bounds check no handler covers is one
  call now, image -697 KB. Left: the fault handler's table (`VM.implicitNullAt`, JIT bodies only today) would
  remove the null checks before a field or array access outright; the checks a handler covers and the divide,
  size, cast and store checks still carry the whole block; the block's two-word halt after a call that never
  returns. Recompile time: 2.6 s before the VM-code checks, 3.7 s with them, 2.8 s after two scans in the
  compiler task were fixed (STATUS 2026-12-18); what is left is spread over the compiler. Implicit null checks for image code were measured and not built
  (STATUS 2026-12-18): the ceiling is -11% of recompile time and steady state does not move. (4) **The dispatch guards**: they need a late-resolve path the host writer does not have
  (`virtualSite`, `helperInto(VIRTUAL_RESOLVE)`); a null slot in image code could throw instead.
- **Code compiled into `kernel8.img` carried no JVMS runtime checks (2026-12-14).** The image writer compiled with
  `Symbols.implicitChecks()` false (`WriterSymbols`, `MetalWriterSymbols`), and every check in `Baseline` was gated on
  it. The same bytecode compiled on the board by the JIT has all of them. The list:
  - **Null check** (`nullCheck`): a field access, array access, `arraylength` or dispatch on null reads through
    address 0 instead of throwing `NullPointerException`.
  - **Bounds check** (`boundsCheck`): an index outside the array reads or writes the neighbouring heap instead of
    throwing `ArrayIndexOutOfBoundsException`.
  - **Divide by zero** (`divisorCheck`): `idiv`/`ldiv`/`irem`/`lrem` by 0 answer 0 (AArch64 `SDIV` does not trap)
    instead of throwing `ArithmeticException`.
  - **Negative array size** (`negativeSizeCheck`): `new T[-1]` allocates, and its length then passes every unsigned
    bounds test, instead of throwing `NegativeArraySizeException`.
  - **Array-store type check** (`aastore`): gated off with the rest, so a value of the wrong class is stored instead
    of throwing `ArrayStoreException`.
  - **`checkcast`** (`imageCheckCast`): a failed cast reaches `Symbols.CHECK_CAST`, which halts; it should throw
    `ClassCastException` as the JIT's path does.
  - **Guards on virtual and interface dispatch**: the null-vtable-slot guard and the itable directory-sentinel guard
    are "metal JIT only", so a dispatch through a pruned or missing slot in image code is a wild branch (#237 minted
    stubs for three `Object` slots only).
  - HotSpot's AOT/CDS code, Graal native-image and Jikes RVM's boot image all keep these checks in ahead-of-time
    code; null checks are mostly implicit (a fault on an unmapped page turned into the exception), which the opt
    tier here already does with page 0 unmapped and is the cheap route for image code too.
  - Measure before and after: image size, and AWFY on the Pi (image-baked `String.equals` and collections are on
    the hot path; the 2026-12-06 `checkcast` card shows how much an out-of-line check can cost there). Code marked
    `Uninterruptible` and the boot path before exceptions can be thrown need to stay check-free.

## Startup: java.base code in the image

- **Ship the methods /run defines compile on the board as image code (an AOT code cache).** On the Pi, FrameBench's
  define (~405 ms after #663) is still ~60% lazy Baseline compiles: 991 methods, 922 of them java.base, 834 in 238
  classes the image holds no code for. Production analogue: Leyden's AOT code cache and OpenJ9's AOT code in the
  shared class cache -- code shipped ahead of time, classes still initialized at run time behind class-init
  barriers. FEASIBILITY CHECK (2026-11-30), prototype not committed:
  - **Shape:** the writer takes the method list (a training run's `lazylog=1` output, java.base only) as roots; every
    class NOT already in the image goes on the `noSnapshot` path (statics zeroed, the real `<clinit>` at first use on
    the board -- `ImageBuilder.noSnapshot`/`bakeNoClinit`, which avoids the host snapshot that killed the earlier
    "bake the warm set" try on `File.FS`); `WriterSymbols.guardedClass` extends the baked init guards (today
    `Locale` only) to those classes. Built and booted: image 40.4 -> 43.1 MB, writer opt-compiled 3,611 methods vs
    2,238. A guarded site's runtime cost is the memoized `ensureInitFor` probe.
  - **Blockers found, in order:** (1) six `Class`-valued statics newly reached -- `Long/Integer/Short/Character/
    Boolean/Byte.TYPE` -- which `StaticSnapshot` cannot bake (`Class.typeAddr` is overlay-only): needs the image's
    class mirrors substituted. (2) itables of `ReferencedKeyMap` and `LazyConstantImpl` bind `hashCode()I`, which
    their interface redeclares and they do not override: `findImpl` needs an `Object` fallback (the vtables already
    bind `java/lang/Object.hashCode()I`). (3) **`Locale.<clinit>` threw `ArrayIndexOutOfBoundsException`** on the
    board, cause unknown (dropping `java/util/Locale*` and `sun/util/locale/*` from the list passed it). (4) **ZIP
    reading then failed `invalid entry CRC (expected 0x885428af but got 0xffffffff)`** -- a checksum that was never
    fed, plausibly an uninitialized table. (3) and (4) are SILENT-WRONG-ANSWER class (rule 2): a class reached by a
    path the baked guards do not cover (they guard getstatic/putstatic/invokestatic/new only, and skip before
    `bringUpRuntime`).
  - **Next step if taken:** root-cause (3) and (4) with small probes FIRST -- they decide whether the guard model is
    sound -- then mirrors for class-valued statics, the itable fallback, a fast inline init check, and the timing.
    The method list and base class list were /tmp/aot-lazy-jb.full and /tmp/aot-base2.txt; the prototype patch
    /tmp/aot-prototype.patch + /tmp/aot-prototype-AotSet.java (volatile: /tmp).
