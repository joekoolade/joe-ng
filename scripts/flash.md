# Flashing joe-ng to a real Raspberry Pi 4

QEMU is a test aid, not ground truth (PLAN.md §6). This is how to run the same
`kernel8.img` on real silicon and watch it over serial. You need a Pi 4 (4 GB),
a micro-SD card, and a **USB-to-TTL serial (3.3 V!) adapter**.

## 1. Assemble the SD-card files

```
scripts/sdcard.sh
```

This builds `kernel8.img` and downloads the two GPU-firmware files into `sdcard/`:

| file          | what it is                                         |
|---------------|----------------------------------------------------|
| `kernel8.img` | joe-ng (our image)                                   |
| `config.txt`  | `arm_64bit=1`, `enable_uart=1`, `core_freq=250`    |
| `start4.elf`  | Pi 4 GPU firmware (the one seed we don't build)    |
| `fixup4.dat`  | Pi 4 GPU firmware                                   |

If you have no network on this machine, grab `start4.elf` and `fixup4.dat`
manually from <https://github.com/raspberrypi/firmware/tree/master/boot> and
drop them in `sdcard/`.

## 2. Format + copy

- Format the SD card as a single **FAT32** partition (the Pi 4 boot ROM reads
  FAT32). On macOS Disk Utility: "MS-DOS (FAT)". On Linux: `mkfs.vfat`.
- Copy everything in `sdcard/` to the root of that partition:
  - macOS:  `cp sdcard/* /Volumes/<NAME>/ && diskutil eject /Volumes/<NAME>`
  - Linux:  `cp sdcard/* /media/$USER/<NAME>/ && sync && umount /media/$USER/<NAME>`

No `bootcode.bin` is needed on the Pi 4 (unlike the Pi 3). No device tree is
loaded (`config.txt` leaves `device_tree=` empty) — joe-ng owns all the hardware.

## 3. Wire up the serial adapter

joe-ng prints on the **mini-UART (UART1)**, GPIO14/15. With the Pi powered OFF,
connect (see the 40-pin header pinout):

| Pi header               | adapter |
|-------------------------|---------|
| GND — physical pin 6    | GND     |
| GPIO14 / TXD — pin 8    | **RX**  |
| GPIO15 / RXD — pin 10   | **TX**  |

TX↔RX cross over. **Do not** connect the adapter's 3.3 V/5 V power — power the Pi
from its own USB-C supply. Never use a 5 V-logic adapter; the Pi's GPIO is 3.3 V.

## 4. Open the serial console (115200 8N1)

Find the adapter's device, then:

- macOS:  `ls /dev/tty.usbserial-*` → `screen /dev/tty.usbserial-XXXX 115200`
- Linux:  `ls /dev/ttyUSB*`        → `screen /dev/ttyUSB0 115200`
  (or `picocom -b 115200 /dev/ttyUSB0`, or `minicom -b 115200 -D ...`)

Exit `screen` with `Ctrl-A` then `k` (macOS) / `Ctrl-A Ctrl-\` .

The console is also the program's keyboard when `ramfs/etc/init` has `stdin=uart`: `System.in` then reads what
you type, line by line, as at a terminal (echo, Backspace, Enter ends the line, Ctrl-D on an empty line is
end-of-file). Without it `System.in` is empty. Try it with `main=demo/StdinDemo`.

## 5. Power on

Insert the SD card, plug in power. Within a second or two you should see:

```
hello from joe-ng
core 166MHz
k
AB
3
7
W?
YNW
RP
E
U
R
*M
F
```

The `core NNNMHz` line is the VPU core clock joe-ng read from the firmware over the
VideoCore mailbox and calibrated the mini-UART baud to. The number varies by board,
firmware and `config.txt` — that is exactly why it is measured rather than assumed.
`core 0MHz` means the firmware did not answer (QEMU, for one, does not implement the
measured-rate tag) and the baud fell back to `Bcm2711.BAUD_115200`.

Note joe-ng asks for the **measured** rate (`GET_CLOCK_RATE_MEASURED`), not the
configured one: on real silicon the plain `GET_CLOCK_RATE` tag echoed back the
`core_freq=200` from `config.txt` while the core was actually running at ~175 MHz —
a 15% baud error, i.e. garbage.

Then the board parks (`wfe`). That's the full feature run — compiled Java on bare
metal — on real hardware. The lines walk the milestones: the banner + object
model + arrays + statics + `<clinit>` + class hierarchy + `instanceof` +
interfaces (`hello…`→`RP`), exceptions (`E`, `U`), the mark-sweep GC (`R`), and
finally the **on-metal runtime class loader** (`*M`) — `*` (0x2A) from two
cross-class Guest/Helper classes parsed, JIT-compiled and linked on the metal,
and `M` from `java.lang.Math.max` loaded out of the JDK's `java.base`. The last
line is the newest and most demanding, so if silicon stops before `*M`, note the
last character: it pinpoints how far the metacircular loader got.

## 6. Later updates over the network (no card swap)

Once the Pi runs an image with the web server (`main=demo/WebServerDemo`, `net=1`) and a boot token, the card can be
updated from the Mac while it sits in the Pi:

```
openssl rand -hex 16 > ramfs/etc/boot.token         # once; gitignored, baked into every image built after it
IMAGE_INIT=scripts/push-init scripts/sdcard.sh      # once more by card: the web server, and that token
scripts/push.sh <pi-ip>                             # from then on
```

`push.sh` builds `out/push-kernel8.img` with `scripts/push-init` as `/etc/init`, sends only the boot files that
differ from the card's (`kernel8.img` by the build id in its trailer, the rest by SHA-256; `-V` hashes the kernel
too), as `<name>.new`, trial-boots them once through the firmware's `tryboot.txt`, waits
for `/version` to answer the new build id, and only then commits. If the trial never answers, a **power cycle**
boots the untouched old files. `-n` shows what would be sent; `-k` sends the kernel only; `-i <img>` pushes an image
built elsewhere. The same steps are buttons on `http://<pi-ip>/boot`.

## 7. A USB memory stick instead of the card (in progress, 2026-12-27)

The Pi 4's bootloader can load the same files from a USB stick, and the VM can use a stick as `/boot`
(`src/board/bcm2711/PiUsb.java`). Measured 2026-12-27 on a USB 2 stick with no SD card: boot, `/boot`, `push.sh`-style trial boot and commit.

- The stick: FAT32 with an MBR partition table (`diskutil eraseDisk FAT32 BOOTFS MBRFormat /dev/diskN`), then
  `CARD=/Volumes/BOOTFS scripts/sdcard.sh`.
- Any socket. The black sockets, and any USB 2 stick, are behind the board's USB 2 hub, which the driver goes
  through (`board.usb.UsbHub`). An external USB 3 hub is not supported.
- `/etc/init`: `bootdev=usb` makes `/boot` the stick even with a card in; with no key the card wins if there is
  one, else the stick.

## Troubleshooting

- **Nothing at all.** Re-seat the SD card and check the FAT32 files are at the
  partition root (not in a subfolder). Confirm `start4.elf`/`fixup4.dat` are
  present. Try a known-good SD card.
- **Garbled / wrong characters (but steady stream).** The baud is off. The
  mini-UART is clocked by the VPU core, whose rate varies by firmware, `config.txt`
  and even which files are on the card (one carrying recovery files boots different
  firmware) — hardcoded divisors broke every time the setup changed. joe-ng therefore
  **asks the firmware** for the core clock over the VideoCore mailbox and computes
  `divisor = hz/(8*115200) - 1` at boot, printing the result as `core NNNMHz`.
  So: if you can read `core NNNMHz`, the baud is self-calibrated and correct. If the
  stream is garbled, the mailbox likely failed — the divisor fell back to
  `Bcm2711.BAUD_115200`. Sanity-check `enable_uart=1` in `config.txt`, and as a last
  resort set that constant to match your board (`hz/921600 - 1`; e.g. 216→200 MHz,
  270→250, 541→500).
- **A little output then it stops.** A hang in the boot/EL-drop/UART path — that's
  real-silicon behavior QEMU didn't exercise. The last character printed tells you
  how far it got.
- **Red LED only, no green blink.** Firmware isn't loading the image — usually a
  bad `config.txt` or missing firmware file.
