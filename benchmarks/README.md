# benchmarks

## Are We Fast Yet (`awfy.jar`)

The Java benchmarks of [Are We Fast Yet](https://github.com/smarr/are-we-fast-yet) (commit `23a67e7`,
`benchmarks/Java/src`), compiled with the seed JDK (26.0.1) plus `AwfyAll.java`, a driver that runs all 14
benchmarks in one boot with the suite's standard inner-iteration counts (from its `rebench.conf`). The licenses
of the benchmark sources are in `awfy-LICENSE.md`.

Run on QEMU virt (HVF):

```
cp benchmarks/awfy.jar ramfs/lib/awfy.jar
VIRT_INIT_EXTRA='classpath=/lib/awfy.jar' scripts/virt.sh AwfyAll 10          # all 14, 10 iterations each
VIRT_INIT_EXTRA='classpath=/lib/awfy.jar' scripts/virt.sh AwfyAll 10 Json     # one benchmark
```

Host control: `java -jar benchmarks/awfy.jar 10 [Benchmark]`.

Rebuild the jar: clone the suite, then

```
javac -d classes $(find are-we-fast-yet/benchmarks/Java/src -name '*.java')
javac -cp classes -d classes benchmarks/AwfyAll.java
jar --create --file benchmarks/awfy.jar --main-class AwfyAll -C classes .
```

### First run (2026-12-03, baseline tier, virt HVF 4 cores vs HotSpot 26.0.1 on the same Mac, 10 iterations)

| Benchmark  | joe-ng ms | HotSpot ms | ratio |
|------------|----------:|-----------:|------:|
| Permute    |       596 |        178 |  3.3x |
| Sieve      |     1,024 |        303 |  3.4x |
| Richards   |     2,371 |        657 |  3.6x |
| DeltaBlue  |       828 |        209 |  4.0x |
| Queens     |       576 |        112 |  5.2x |
| Mandelbrot |     1,978 |        348 |  5.7x |
| CD         |     2,338 |        317 |  7.4x |
| Bounce     |       854 |        114 |  7.5x |
| Storage    |     4,232 |        495 |  8.5x |
| List       |     1,707 |        185 |  9.2x |
| Havlak     |     7,115 |        712 | 10.0x |
| Towers     |     1,672 |        156 | 10.7x |
| Json       |     7,668 |        538 | 14.3x |
| NBody      |    12,575 |        134 |   94x |

Geometric mean ~7.8x. NBody (double arithmetic on fields) is the outlier.

NBody's cost was `Math.sqrt`: JDK 26 computes it in software (`FdLibm.Sqrt`, a bit loop) and nothing lowered it.
It is one `FSQRT` since 2026-12-04 (STATUS.md): NBody 12.2 s -> 1.24 s on virt, about 9x HotSpot, and on the Pi
52.6 s -> 9.0 s (AWFY geomean -12%).
