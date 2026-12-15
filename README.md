# joe-ng

A **metacircular Java VM** that runs Java programs without an OS. Java classes go in; an executable binary comes out and boots on a machine with **no operating system
underneath it**.

It runs today on AArch64, on two machines: a **Raspberry Pi 4** (real hardware) and
QEMU's `virt` machine. The VM is not tied to either. Everything a board needs sits
behind one interface, and the processor-specific part is the instruction encoder
and the compiler back end, so it can be ported to other boards and other
processors (see [Ports](#ports)).

There is no C, no external assembler, no
linker, no GRUB. The instruction encoder, the bytecode compiler, the classfile
parser, the boot-image writer, and the processor's boot sequence are all ordinary
Java. joe-ng emits raw instruction *words* and does its own
layout, relocation and image emission.

Exactly two things are taken rather than built: a stock JVM to run the writer,
and whatever the machine uses to load the image (on the Pi, its GPU firmware).
Nothing else touches it. The seed JVM is a permanent build-time tool, like
`javac`: the writer is not meant to run on the metal.

```
  your .class files
      │
  boot-image writer (Java, on the seed JVM)
      │   parses classfiles, lays out objects / TIBs / statics,
      │   compiles bytecode → raw machine words, relocates to the load address
      ▼
  boot image  (entry code + compiled methods + object graph)
      │   the machine's loader places it and jumps to its first word
      ▼
  compiled VM.boot, now machine code:  CPU setup, stack, console … runs Java on the metal
      │   the image contains compiled copies of the parser and compiler,
      ▼
  so the VM loads and JIT-compiles new .class files itself, on bare metal
```

That last step is the point of the whole design. The classfile parser and the
baseline compiler are just runtime classes, so the writer can run them on the
seed JVM *and* ship compiled copies inside the image.

## Try it

Needs JDK 26, `make`, and `qemu-system-aarch64` for the emulator path. The build
bakes the seed JDK's own `java.base` into the image, and the `guestsrc/` overlays are
taken from JDK 26 source; the two must be the same feature release.

```sh
make test                              # build + run the host test suite
scripts/virt.sh demo/HelloDemo         # build an image for QEMU `virt` and boot it on the console
scripts/virt.sh --fwd 8080:80 demo/WebServerDemo   # the web server, at http://localhost:8080/
```

`scripts/virt.sh` needs no hardware. It runs under HVF on Apple silicon, or with
`--tcg` on any host, with four cores and (with `--net` or `--fwd`) a virtio
network card. Quit QEMU with Ctrl-A X.

To run it on real hardware, see [Raspberry Pi 4](#raspberry-pi-4).

## Ports

| Machine | Processor | Console | Network | Notes |
| --- | --- | --- | --- | --- |
| Raspberry Pi 4 (BCM2711) | 4 × Cortex-A72 | mini-UART | onboard CYW43455 WiFi | real hardware; SD card boot files, updated over the network |
| QEMU `virt` | AArch64 (HVF or emulated) | PL011 | virtio-net | `scripts/virt.sh` |

The board is chosen when the image is built. `src/board/Platform.java` is the
table of operations a board supplies: console, interrupt controller, timer,
starting the other cores, network link, reset. Each board has one class that
fills it in (`board/bcm2711/Bcm2711Platform`, `board/virt/VirtPlatform`), and
drivers shared between boards live beside them (`board/arm` has the GIC, PL011
and PSCI). The VM, the collector, the scheduler, the class loader and the
TCP/IP stack do not know which board they are on.

A new board on a processor already supported needs a `Platform` class, its
device drivers, and the writer told where the image loads and how the machine
enters it.

A new processor needs more: an instruction encoder (`src/asm`), a back end
for the baseline compiler and for the optimizing tier (`src/compiler`), the
privileged intrinsics in `src/magic`, and the boot, exception-entry and
context-switch code, which is written in Java against those intrinsics. The
classfile parser, object model, class loader, collector and libraries are
processor-independent. Only AArch64 exists today.

## The web server

`demo/WebServerDemo` is a small HTTP server written against stock
`java.net.ServerSocket`, running over joe-ng's own network drivers and TCP/IP
stack. Its front page shows the date and time, which comes from SNTP when the
network comes up. It links to live VM statistics pages, each read from the VM's
counters when the page is requested:

| Page | Shows |
| --- | --- |
| `/memory` | heap and code arena |
| `/gc` | collections, pauses, sweeps |
| `/locks` | monitors and semaphores |
| `/threads` | every task, its state and priority |
| `/net` | IP/TCP/UDP counters and link transmit stats |
| `/boot` | the SD card's boot files; upload, trial-boot and commit new ones (Raspberry Pi 4, below) |
| `/run` | run a `.jar` or `.class`, uploaded or downloaded by the board, and show its output (below) |

The server answers one connection at a time and closes each one
(`Connection: close`). An accepted socket has a read timeout, so a browser's
speculative connection that never sends a request can't stall it.

Changing anything through it (`/run`, `/boot`) needs a shared token, which is
baked into the image. Create it before building:

```sh
openssl rand -hex 16 > ramfs/etc/boot.token   # gitignored
```

### Run a program from the network

The web server runs a `.jar` (its `Main-Class`) or a single `.class` in the
running VM, and answers with what the program printed to `System.out` and
`System.err`. This needs the token. You can do it from the `/run` page, which
shows the output and this boot's runs, or with curl. The examples use a Pi's
address; under `scripts/virt.sh --fwd 8080:80` it is `localhost:8080`.

```sh
TOK="X-Boot-Token: $(cat ramfs/etc/boot.token)"
# upload: the request body is the program
curl -T app.jar -H "$TOK" "http://192.168.1.247/run/app.jar?args=one+two"
curl -T Hello.class -H "$TOK" "http://192.168.1.247/run/Hello.class"
# download: the board fetches it over http or https
python3 -m http.server 8000 &
curl -X POST -H "$TOK" "http://192.168.1.247/run?url=http://192.168.1.162:8000/app.jar"
```

`main=<class>` in the query runs a class other than the manifest's. `main`
runs on a thread of its own, and the request waits for it for up to `wait=`
seconds (default 30, at most 600). The reply is 200 when `main` finished in
that time (the last line says whether it returned, threw or called
`System.exit`), 422 when the program was refused before `main`, and 502 when
the download failed. A program still running after the wait gets 202 with its
output so far, and goes on; `GET /run/<n>` answers its output until it is done
(the page follows it for you):

```sh
curl -T app.jar -H "$TOK" "http://192.168.1.247/run/app.jar?wait=1"
# [run #3 still running after 1 s: GET /run/3 for its output]
curl http://192.168.1.247/run/3
```

A run can be stopped, with the page's Stop button or:

```sh
curl -X POST -H "$TOK" "http://192.168.1.247/run/3/stop?grace=2"
```

Its threads are interrupted first, so a program waiting in `sleep`, `wait`
or `join` can finish on its own. After `grace` seconds (default 2), every
thread still running throws an error at the next loop header of the
program's own code, so its `finally` blocks run and its locks are released.
A program that catches that error and carries on is ended at that loop
header 2 s later.

Limits:

- The VM has one class namespace, so each class name loads once per boot.
  Sending the same file again runs it again, and its statics keep their
  values. A changed class under the same name is refused: rename the classes
  or reboot.
- A stop reaches a thread at the loops of the program's own classes. A thread
  blocked inside a JDK call that ignores interrupts (some I/O) stops only
  when that call returns.
- `System.exit` (and `Runtime.halt`) ends the run, not the board: the reply
  ends with `[System.exit(N) called by thread "main"; ...]`. The program's
  shutdown hooks do not run. If a thread other than `main` exits, only that
  thread ends and `main` carries on.

## Raspberry Pi 4

The Pi 4 is the hardware joe-ng is developed and validated on: a BCM2711 with
four Cortex-A72 cores.

- The image is a raw `kernel8.img`, loaded by the Pi's GPU firmware at `0x80000`
  and entered at EL2; joe-ng drops to EL1 and runs everything there.
  `config.txt` needs `arm_64bit=1`.
- The console is the mini-UART on GPIO14/15, 115200 8N1.
- The network is the onboard CYW43455 WiFi, over joe-ng's own SDIO and WiFi
  drivers (WPA2-PSK or open networks).
- `make qemu` boots the Pi image under QEMU's `raspi4b` machine, which emulates
  only part of the board; `scripts/virt.sh` is the fuller emulator target.
- `scripts/sdcard.sh` assembles a bootable FAT32 payload, and
  [`scripts/flash.md`](scripts/flash.md) covers the wiring and troubleshooting.
- The mini-UART baud is derived from the VPU core clock, which is *not*
  predictable: it changed between firmware builds and even between SD cards.
  Three hardcoded divisors each worked on one setup and produced garbage on the
  next. joe-ng asks the firmware for the **measured** rate at boot, because
  `GET_CLOCK_RATE` echoes back the rate you asked for (200 MHz) while the
  silicon runs at another (166 MHz).

### Run the web server on the Pi

It needs a Pi 4 (the onboard CYW43455 WiFi), an SD card with a FAT32 boot
partition, and a WPA2-PSK or open network. A USB-TTL serial adapter is optional,
but it's how you learn the board's address.

1. **Give it your network.** Copy the example and fill in your SSID and password.
   `ramfs/etc/wifi.conf` is gitignored, so it is never committed.

   ```sh
   cp ramfs/etc/wifi.conf.example ramfs/etc/wifi.conf
   $EDITOR ramfs/etc/wifi.conf      # ssid=...  psk=...
   ```

2. **Make it the program the image launches.** `ramfs/etc/init` names the main
   class. `net=1` brings up WiFi, DHCP and SNTP before `main` runs.

   ```sh
   printf 'main=demo/WebServerDemo\nnet=1\n' > ramfs/etc/init
   ```

   An optional `args=` line sets the port (default 80) and the time zone
   (default UTC). For example, `args=8080 America/Chicago`.

3. **Build and write the card.** `scripts/sdcard.sh` runs `make image`, fetches
   the Pi's GPU firmware (`start4.elf`, `fixup4.dat`) into `sdcard/`, then, on
   macOS, copies the boot files to `/Volumes/bootfs`, verifies them byte for
   byte, and ejects the card. On other systems, copy `kernel8.img`, `config.txt`,
   `start4.elf`, `fixup4.dat` and `armstub/*.bin` from `sdcard/` onto the boot
   partition yourself.

   ```sh
   scripts/sdcard.sh
   ```

4. **Boot it and find the address.** On the serial console (115200 8N1), the
   server reports when it's ready:

   ```
   wifi: bring-up
   ...
   web: listening on port 80
   web: open http://192.168.1.247/
   web: waiting for connections
   ```

   Then browse to that address, or:

   ```sh
   curl http://192.168.1.247/
   curl http://192.168.1.247/threads
   ```

   Without serial, look up the board's DHCP lease in your router's client list.
   Each request is logged on the console as it is served.

If the serial log shows `wifi: join timeout`, check the SSID and password in
`wifi.conf`. `web: no network interface yet` means the join failed before the
server started.

### Update the card over the network

Once the Pi is running the web server, it can write its own boot files, so the
card stays in the board. Updates need the token (see [The web server](#the-web-server)).
Create it before the build in step 3, so the first card already carries it.
Without the token, the `/boot` page is read-only and every change is refused.

From then on, one command builds an image and makes it live:

```sh
scripts/push.sh 192.168.1.247
```

It sends only the boot files whose SHA-256 differs from the card's, as
`<name>.new`. Then it reboots the Pi into them once, using the firmware's
`tryboot.txt`. Only when the new image answers `/version` with its own build id
does it commit: each file is renamed over the old one, and `config.txt` goes
last. If the new image never comes up, nothing live has changed, and a power
cycle boots the old files.

`push.sh -n` shows what would be sent without sending it. The same steps are
buttons on `http://<pi>/boot`, for uploading a file from a browser.
[`scripts/flash.md`](scripts/flash.md) has the details.

To go back to the default program, restore `ramfs/etc/init`, for example with
`git checkout ramfs/etc/init`.

## What it prints, and why each line is there

This is the feature run — every line is a milestone proving itself on the metal,
shown here as a Pi 4 prints it (QEMU's `raspi4b` reports the clock as
`core 0MHz` since it doesn't implement the measured-rate mailbox tag).

```
hello from joe-ng     compiled VM.boot: EL2→EL1, stack, UART, interned string literal
core 166MHz           VPU core clock read from firmware over the mailbox (see below)
k                     heap object + constructor + field, read back via vtable dispatch
AB                    a real heap byte[]: allocation, arraylength, element access
3                     static fields (getstatic/putstatic) in the image statics area
7                     <clinit> — static initialisers run eagerly at boot
W?                    class hierarchy: Dog's override vs Animal's base, one vtable slot
YNW                   instanceof (yes / no) and a checkcast, walking the Type chain
RP                    interfaces: Robot vs Phone dispatched through a Speaker reference
E                     an exception thrown and caught in the same method
U                     an exception caught after unwinding across a stack frame
R                     mark-sweep GC: this allocation was served from the free list
*M                    the runtime class loader (below)
```

That last line is the headline. The `*` comes from classfiles the VM had never
seen at build time — embedded as raw bytes, then parsed, JIT-compiled to A64 and
linked **on bare metal**, exercising `new`, fields, all four `invoke*` forms,
`<clinit>`, class hierarchies with flattened vtables, `instanceof`, and interfaces
with itables. The `M` is `java.lang.Math.max` pulled straight out of the seed
JDK's `java.base` and compiled on the metal the same way.

## Status

Working, and confirmed on real hardware (a Pi 4) — not just under emulation.

| Milestone | State |
|---|---|
| M0 — writer emits a booting image | done |
| M1 — first light: compiled `VM.boot` prints over UART | done |
| M2 — object model, multi-class, real cross-class calls | done |
| M3 — heap, `new`, instance fields | done |
| M4 — runtime class loading on bare metal | done |
| M5 — one parser and compiler shared by the writer and the metal | done |
| M6 — GC, exceptions | collector + unwinding working |

M5 is closed. The JDK-free pipeline,
[`classfile/ClassReader`](src/classfile/ClassReader.java), `A64Enc` and
`compiler/Baseline`, is the *same source* in both worlds: the writer runs it on the
seed JVM, and the image carries compiled copies that the VM uses on the metal.
Running the writer itself on the metal was dropped as a goal on 2026-08-28, so the
seed JVM stays (see [`PLAN.md`](PLAN.md) §M5).

## Layout

```
src/asm/          A64 instruction encoder → raw 32-bit words, and a code buffer
src/compiler/     bytecode → A64 baseline compiler (compile-only, no interpreter)
src/classfile/    classfile parsers — including the shared, JDK-free ClassReader
src/objectmodel/  the guest object model: headers, TIBs, field/array layout
src/writer/       layout, relocation, and raw boot-image emission
src/vm/           VM.boot, heap, GC, exception unwinding, on-metal class loader
src/magic/        intrinsics: privileged ops, raw memory, unsafe type adapters
src/board/        the board interface (Platform, Irq, Uart) and drivers shared by boards
src/board/bcm2711/ Raspberry Pi 4: mini-UART, GPIO, VideoCore mailbox, SD/SDIO
src/board/cyw43/  the Pi's CYW43455 WiFi chip
src/board/virt/   QEMU virt: virtio-net, virtio-rng
src/board/arm/    Arm parts any board may use: GIC, PL011, PSCI
test/             homegrown harness — no third-party test framework
```

## Reading further

- [`PLAN.md`](PLAN.md) — the milestone plan and the design rationale. Source of truth.
- [`CLAUDE.md`](CLAUDE.md) — standing constraints and a detailed record of what
  works, including the traps. One worth knowing: interface dispatch cannot use a
  fixed vtable slot, because two classes may implement the same method at
  different slots. The regression test is built so it *fails* without an itable,
  rather than passing by luck.
- [`STATUS.md`](STATUS.md) — the per-change record: what each change fixed and how it was measured.
- [`SOURCES.md`](SOURCES.md) — the references consulted (ARM ARM, BCM2711 docs).

## Licence

[Eclipse Public License 2.0](LICENSE) — the same licence as Jikes RVM and
OpenJ9, which keeps joe-ng compatible with the JVM prior art it draws concepts
from.
