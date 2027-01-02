# joe-ng build — front door.
#
# Java cross-compiles a whole source set (per-file make rules fight javac), so
# this is a task runner with a stamp for skip-if-unchanged rather than a per-file
# incremental build. Standard host tools only (make, javac, java) — nothing joe-ng
# itself depends on; the VM is still all our own Java (PLAN.md §0).
#
# Targets:
#   make          compile, run tests, emit kernel8.img   (default)
#   make build    compile the source tree
#   make test     run the unit tests
#   make image    emit kernel8.img (multi-class runtime, compiled from bytecode)
#   make qemu     boot the image in QEMU and assert the banner (test aid, not truth)
#   make junit    download the JUnit console-standalone jar into jars/ (host tooling)
#   make clean    remove build artifacts

JAVAC   ?= javac
JAVA    ?= java
OUT     := out
IMG     := kernel8.img
# `make image IMAGE_INIT=<file>` bakes <file> as /etc/init in place of ramfs/etc/init (scripts/push.sh does).
IMAGE_INIT ?=
# `make image OPT=<spec>` (all, or a comma list of method keys / owner.* / pkg/** globs) selects image methods for the
# optimizing tier (PLAN.md "The optimizing compiler"); methods carrying @magic.Optimize are selected with no flag.
# Default all (2026-12-06): image-baked java.base -- String.equals, StringLatin1.equals -- has no hotness counter, so
# the board never recompiles it; baking it optimized took AWFY Json -9.9% and the define -20% on the Pi.
# `OPT=` (empty) builds the all-Baseline image.
OPT ?= all
# Host tools + host-side unit tests. JDK test programs under test/jdk are GUEST programs (compiled against the
# java.base overlay by the `jdktests` target), not host code, so exclude them here; test/realjdk is guest code
# too (compiled by `jdktests` against the real java.base).
SOURCES := $(shell find src test -name '*.java' -not -path 'test/jdk/*' -not -path 'test/realjdk/*')
# Guest sources (the mini java.base + the demand-loaded demo). Compiled as a java.base
# patch so java/lang/* carry their real names; embedded raw and loaded on the metal (M4).
# --add-reads lets the patched java.base see magic.Magic (the scheduler intrinsics).
GUESTSRC := $(shell find guestsrc -name '*.java')

# Defined ABOVE `build:` because a rule's prerequisite list is expanded when make reads the line.
JDK_TREE ?= /Users/joe/git/jdk
JAVA_SECURITY := ramfs/conf/security/java.security
JAVA_SECURITY_SRC := $(JDK_TREE)/src/java.base/share/conf/security/java.security
MAKE_JAVA_SECURITY := $(JDK_TREE)/make/jdk/src/classes/build/tools/makejavasecurity/MakeJavaSecurity.java
TZDB := ramfs/lib/tzdb.dat
# The trust store and its two companions, at java.home ("/") + lib/security/: cacerts is the default TrustManager's
# KeyStore (sun.security.ssl.TrustStoreManager), blocked.certs the distrusted-certificate list
# (sun.security.util.UntrustedCertificates), public_suffix_list.dat the registered-domain data a wildcard
# hostname match consults (sun.security.util.RegisteredDomain).
LIB_SECURITY := ramfs/lib/security/cacerts ramfs/lib/security/blocked.certs ramfs/lib/security/public_suffix_list.dat
# The JCE jurisdiction policy files, at java.home ("/") + conf/security/policy/<crypto.policy>/, where
# javax.crypto.JceSecurity.<clinit> reads them; without them that initializer fails ("Can't read cryptographic policy
# directory: unlimited") and every Cipher/Mac/KeyGenerator/SSLContext throws NoClassDefFoundError after it.
CRYPTO_POLICY_SRC := $(JDK_TREE)/src/java.base/share/conf/security/policy
CRYPTO_POLICY := $(patsubst $(CRYPTO_POLICY_SRC)/%,ramfs/conf/security/policy/%,$(shell find $(CRYPTO_POLICY_SRC) -name '*.policy'))
# java.base's own RESOURCES (inside lib/modules, so read through jrt:/), at ramfs/lib/java.base/<path>, where
# Class.getResourceAsStream falls back to for a name the classpath jar does not hold.
JAVA_BASE_RES := ramfs/lib/java.base/java/util/currency.data \
	ramfs/lib/java.base/jdk/internal/icu/impl/data/icudata/nfc.nrm \
	ramfs/lib/java.base/jdk/internal/icu/impl/data/icudata/nfkc.nrm \
	ramfs/lib/java.base/jdk/internal/icu/impl/data/icudata/uprops.icu \
	ramfs/lib/java.base/jdk/internal/icu/impl/data/icudata/ubidi.icu \
	ramfs/lib/java.base/java/lang/uniName.dat \
	ramfs/lib/java.base/sun/text/resources/LineBreakIteratorData \
	ramfs/lib/java.base/sun/text/resources/WordBreakIteratorData \
	ramfs/lib/java.base/sun/text/resources/SentenceBreakIteratorData \
	ramfs/lib/java.base/sun/net/www/content-types.properties
SEED_JAVA_HOME := $(shell $(JAVA) -XshowSettings:properties -version 2>&1 | awk -F'= ' '/java.home/{print $$2}')

.PHONY: all build test image qemu junit clean

all: test image

build: $(OUT)/.stamp guest $(JAVA_SECURITY) $(CRYPTO_POLICY) $(TZDB) $(LIB_SECURITY) $(JAVA_BASE_RES)

# The guest's security properties file, at the path stock java.security.Security reads it from: java.home ("/")
# + conf/security/java.security. GENERATED, not vendored: the JDK tree carries a TEMPLATE (`.tbd` provider
# numbers, `#ifdef` platform blocks, `crypto.policydir-tbd`), and this runs the JDK's OWN build tool on it with
# the arguments the JDK build passes for a linux-aarch64 target -- so the guest reads the file a Linux JDK ships
# (stock classes baked here are the Linux variants, and the board is aarch64). Unlimited crypto is the JDK
# build's default.
$(JAVA_SECURITY): $(JAVA_SECURITY_SRC) $(MAKE_JAVA_SECURITY)
	@mkdir -p $(dir $@)
	$(JAVA) $(MAKE_JAVA_SECURITY) $(JAVA_SECURITY_SRC) $@ linux aarch64 unlimited

# COPIED from the JDK tree like the java.security template it pairs with (crypto.policy=unlimited names the
# directory); the files are plain grant text, the same for every platform.
ramfs/conf/security/policy/%.policy: $(CRYPTO_POLICY_SRC)/%.policy
	@mkdir -p $(dir $@)
	cp $< $@

# The time-zone rules, at the path stock sun.util.calendar.ZoneInfoFile reads them from: java.home ("/") +
# lib/tzdb.dat. COPIED from the seed JDK, not vendored: the seed's java.base IS the one the writer bakes, so its
# tzdb.dat is the file those classes were built to read (same format version, same TZDB release).
$(TZDB): $(SEED_JAVA_HOME)/lib/tzdb.dat
	@mkdir -p $(dir $@)
	cp $< $@

# COPIED from the seed JDK for the reason tzdb.dat is: the files its java.base was built to read.
ramfs/lib/security/%: $(SEED_JAVA_HOME)/lib/security/%
	@mkdir -p $(dir $@)
	cp $< $@

# java.util.Currency reads its ISO 4217 tables from the java.base RESOURCE /java/util/currency.data
# (Currency.class.getResourceAsStream); BreakIterator's rule data is sun/text/resources/*BreakIteratorData (read
# through Module.getResourceAsStream); Character.getName's names are java/lang/uniName.dat; Normalizer/Bidi's
# ICU tables are jdk/internal/icu/impl/data/icudata/*. COPIED from the
# seed's modules image for the reason tzdb.dat is: the seed's java.base is the one the writer bakes. One
# pattern rule serves them all; JAVA_BASE_RES is the list, so it is the set the VM serves.
ramfs/lib/java.base/%: scripts/JrtCopy.java
	$(JAVA) scripts/JrtCopy.java java.base/$* $@

# Recompile the whole set whenever any source is newer than the stamp.
# Purge the src-side DEMAND-LOADABLE packages first, for exactly the reason the guest purge below exists:
# an incremental javac never deletes the .class of a REMOVED source, and ImageBuilder.demandLoadable ships
# crypto/* and zip/* into the classDir by PREFIX -- so a retired class keeps being embedded and stays
# reachable by name from guest code. Those two are the only src packages that ship (everything else
# demandLoadable names comes from guestsrc and is purged there). MEASURED, not hypothetical: deleting
# crypto/Sha1 shrank the image by 304 bytes instead of ~2 KB, because the stale out/crypto/Sha1.class was
# still in the classDir of every image. Third instance of this defect, after org/ and sun/.
#
# AND FOR THE SAME REASON, A HOST TEST MUST NOT DECLARE `package crypto;` OR `package zip;`. Those prefixes
# ship, so a test in them rides into every kernel8.img and becomes reachable by name from guest code through
# Class.forName. CryptoTest and ZipTest did exactly that -- 28,944 image bytes, MEASURED, more than the whole
# baked crypto/Digest -- and they live in `hosttest` now. New host tests go there, not into a shipped package.
$(OUT)/.stamp: $(SOURCES)
	@mkdir -p $(OUT)
	rm -rf $(OUT)/crypto $(OUT)/zip
	$(JAVAC) -d $(OUT) $(SOURCES)
	@touch $@

# Compile the guest tree into out/ after the main set (it references magic.Magic there).
# ALWAYS purge the guest output packages (java/ jdk/ demo/ org/ come only from guestsrc) before recompiling: an
# incremental javac never deletes the .class of a REMOVED source, so a retired guest class (e.g. a mini
# java/lang/String swapped for stock) would leave a stale .class that registerTree keeps embedding — the build
# would silently keep running the old class. org/ was MISSING from this list and cost exactly that: after the
# hand-written org/junit/jupiter stubs were deleted, their stale .class files stayed in out/, were baked into
# the image, and shadowed the real JUnit in the runtime jar -- a probe "proving" the real API worked on metal
# was in fact still running the stubs. The guest tree is small; a clean recompile each build is cheap and
# keeps "delete the source" honest.
.PHONY: guest
guest: $(OUT)/.stamp
	rm -rf $(OUT)/java $(OUT)/javax $(OUT)/jdk $(OUT)/sun $(OUT)/demo $(OUT)/org
	$(JAVAC) --patch-module java.base=guestsrc --add-reads java.base=ALL-UNNAMED -cp $(OUT) -d $(OUT) $(GUESTSRC)

test: build
	$(JAVA) -cp $(OUT) asm.A64Test
	$(JAVA) -cp $(OUT) objectmodel.ObjectModelTest
	$(JAVA) -cp $(OUT) classfile.ClassReaderTest $(OUT)
	$(JAVA) -cp $(OUT) classfile.RefMapTest $(OUT)
	@# The bytecode verifier: no method of java.base or of this build may be refused, and on single-byte mutants of
	@# one class (no static initializer, so nothing mutated runs) its verdict must match HotSpot's.
	$(JAVA) -cp $(OUT) classfile.VerifyCorpus --jrt --dir $(OUT) --mutate compiler/RefMaps 20000
	@# The same by type inference (what a class older than version 50 gets): all of java.base, then the mutants with
	@# the class marked version 49 (HotSpot's old verifier answers) and 50 (HotSpot fails over to it).
	$(JAVA) -cp $(OUT) classfile.VerifyCorpus --infer --jrt
	$(JAVA) -cp $(OUT) classfile.VerifyCorpus --major 49 --dir $(OUT) --mutate compiler/RefMaps 20000
	$(JAVA) -cp $(OUT) classfile.VerifyCorpus --major 50 --dir $(OUT) --mutate compiler/RefMaps 20000
	@# The bound on inference time: a method built to need many walks is refused, one just under the bound is not.
	$(JAVA) -cp $(OUT) classfile.VerifySlow
	@# The protected check and the class-level rules (final, sealed, supertypes), on classes built to break them: each verdict must be HotSpot's.
	$(JAVA) -cp $(OUT) classfile.VerifyAccess
	@# Subroutines (jsr/ret), which only inference verifies: each verdict must be HotSpot's.
	$(JAVA) -cp $(OUT) classfile.VerifyJsr
	@# JOENG_IMAGE_CHECKS=0: the fixtures pin the check-free encodings word for word (compiler/ is checked by default).
	JOENG_IMAGE_CHECKS=0 $(JAVA) --add-opens java.base/java.lang=ALL-UNNAMED --add-opens java.base/java.util=ALL-UNNAMED -cp $(OUT) compiler.CompilerTest $(OUT)
	JOENG_IMAGE_CHECKS=0 $(JAVA) -cp $(OUT) compiler.UnboxedTest $(OUT)
	$(JAVA) -cp $(OUT) compiler.opt.OptIrTest $(OUT)
	$(JAVA) -cp $(OUT) compiler.opt.AllocTest
	$(JAVA) -cp $(OUT) asm.A64EmuTest
	$(JAVA) --add-opens java.base/java.lang=ALL-UNNAMED --add-opens java.base/java.util=ALL-UNNAMED -cp $(OUT) writer.OptDiff $(OUT) 100
	JOENG_OPT_CHECKS=1 $(JAVA) --add-opens java.base/java.lang=ALL-UNNAMED --add-opens java.base/java.util=ALL-UNNAMED -cp $(OUT) writer.OptDiff $(OUT) 100
	$(JAVA) -cp $(OUT) compiler.opt.OptCorpus --oracle --jrt $(OUT)
	$(JAVA) -cp $(OUT) hosttest.CryptoTest
	$(JAVA) -cp $(OUT) hosttest.ZipTest
	$(JAVA) -cp $(OUT) overlay.OverlayCheck --baseline test/overlay/known-gaps.txt

# A guestsrc/ overlay WINS the name, so every stock member it does not declare CEASES TO EXIST -- with no
# build error and no NoSuchMethodError. The call resolves nowhere and surfaces on metal as
# `DENYLIST TRAP: call into a pruned (metal-absent) class`, naming a denylist the class is not even on. That
# trap has cost nine separate debugging sessions (StringBuilder/Appendable, Class.getPrimitiveClass, the
# wrappers' TYPE, Throwable.initCause, Character.toString, Boolean.getBoolean, the Collections unmodifiable*
# family, ConcurrentHashMap.<init>(IFI)V, AtomicReferenceArray.getOpaque, DecimalDigits.appendPair).
#
# The check does NOT diff overlay against stock -- overlays are deliberately minimal, so that is thousands of
# lines of intended absence. It asks whether anything WE SHIP still REFERENCES a dropped member, which is
# exactly the set that can trap. `test` runs it against whatever is in ramfs/lib; run this target for the full
# signal, since ConcurrentHashMap.<init>(IFI)V is called from the JUnit jar and from nowhere else in the tree.
.PHONY: overlaycheck
overlaycheck: build junitjar
	$(JAVA) -cp $(OUT) overlay.OverlayCheck --baseline test/overlay/known-gaps.txt

# Regenerate the backlog after deliberately accepting new gaps. Read the diff before committing it: the point
# of the file is that a NEW line is a decision, not a rubber stamp.
.PHONY: overlaycheck-update
overlaycheck-update: build junitjar
	$(JAVA) -cp $(OUT) overlay.OverlayCheck --write test/overlay/known-gaps.txt

# The DEEP scan adds the stock java.base classes as callers -- the true set of "would trap if reached", and
# about 1059 members wider. Not the default: most of java.base is never reached on metal, so folding it into
# the baseline would bury the ~57 gaps in code we actually ship, and a check nobody reads is how the one that
# mattered got missed. Reach for this when a trap's caller IS stock library code: Character.getType was dropped
# and its only caller is java.time.format.DateTimeFormatterBuilder, invisible to the shallow scan.
.PHONY: overlaycheck-deep
overlaycheck-deep: build junitjar
	$(JAVA) -cp $(OUT) overlay.OverlayCheck --deep --baseline test/overlay/known-gaps.txt || true

# PLACEMENT IS LOAD-BEARING: this section must sit ABOVE `jdktests` and `junitjar`. Make expands a rule's
# PREREQUISITES when it READS the rule, so with JUNIT_JAR defined further down the file those two targets
# read `$(JUNIT_JAR)` as EMPTY and end up with no jar prerequisite at all -- the download rule never fires,
# and junitjar's recipe then cp's a file nothing built (`cp: ... No such file or directory`) on a fresh
# clone. It did exactly that. Recipes are fine wherever they sit (they expand at run time); prerequisites
# are not. Check with `make -pn junitjar | grep '^junitjar:'` -- it must name the jar.
# ----- JUnit (HOST-side test tooling) -------------------------------------------------------------
# The console-standalone jar bundles the Jupiter API + engine + a runner in one file, so host tests
# need no build tool. Downloaded on demand into jars/ (gitignored) rather than vendored: it is a 3 MB
# binary and this repo deliberately carries no third-party jars.
#
# It is now BOTH the host test tool and the guest's JUnit API: the hand-written guestsrc/org/junit/jupiter/*
# stubs are gone, so tests compile against the real annotations and Assertions and the classes are loaded at
# RUNTIME out of a RAMFS copy of this jar (vm/JarFs via /etc/init's `classpath=`), never baked into the image.
# The stubs had to go precisely because they carried the same fully-qualified names and would shadow the real
# ones. (What the engine itself needs beyond this -- annotation element values, ServiceLoader, java.nio.file --
# is still open; `java.lang.invoke` turned out NOT to be a blocker: every invoke reference in the jar is an
# ordinary lambda/string-concat bootstrap, which joe-ng's JIT compiles itself.)
#
# Overriding JUNIT_VERSION requires overriding JUNIT_SHA256 to match -- the pin is per-version. Set
# JUNIT_SHA256= (empty) to skip verification entirely.
JUNIT_VERSION ?= 6.1.3
JUNIT_SHA256  ?= e62b96ac475dbcde8599ea905d088f65d90778f86e259b856a49fa5c4ea256ec
JUNIT_JAR     := jars/junit-platform-console-standalone-$(JUNIT_VERSION).jar
JUNIT_URL     := https://repo1.maven.org/maven2/org/junit/platform/junit-platform-console-standalone/$(JUNIT_VERSION)/junit-platform-console-standalone-$(JUNIT_VERSION).jar

.PHONY: junit
junit: $(JUNIT_JAR)

# Download to a .tmp and only rename after the checksum matches, so an interrupted or tampered
# fetch never leaves a jar make would treat as up to date on the next run.
$(JUNIT_JAR):
	@mkdir -p jars
	curl -fsSL -o $@.tmp $(JUNIT_URL)
	@if [ -n "$(JUNIT_SHA256)" ]; then \
	  if command -v shasum >/dev/null 2>&1; then a=`shasum -a 256 $@.tmp | cut -d' ' -f1`; \
	  else a=`sha256sum $@.tmp | cut -d' ' -f1`; fi; \
	  if [ "$$a" != "$(JUNIT_SHA256)" ]; then \
	    rm -f $@.tmp; \
	    echo "junit: SHA-256 mismatch"; echo "  expected $(JUNIT_SHA256)"; echo "  actual   $$a"; \
	    exit 1; \
	  fi; \
	  echo "junit: SHA-256 verified"; \
	fi
	@mv $@.tmp $@
	@ls -l $@

# Unmodified JDK tests run as manifest mains: compiled against the guest java.base overlay into the classDir.
# They are unnamed-package, so they can't join the guestsrc --patch-module set -- compile them separately.
# Add files to JDKTESTS to embed more. (Demand-loaded: only pulled when named as the manifest main.)
JDKTESTS ?= test/jdk/java/lang/Thread/GenerifyStackTraces.java test/jdk/java/lang/Thread/HoldsLock.java test/jdk/java/lang/Thread/IsAlive.java test/jdk/java/lang/Thread/ITLConstructor.java test/jdk/java/lang/Thread/JoinWithDuration.java test/jdk/java/lang/Thread/JoinWithDurationRun.java test/jdk/java/lang/Thread/MainThreadTest.java test/jdk/java/lang/Thread/NullStackTrace.java test/jdk/java/lang/Thread/SleepSanity.java test/jdk/java/lang/Thread/SleepSanityRun.java test/jdk/java/lang/Thread/SleepWithDuration.java test/jdk/java/lang/Thread/SleepWithDurationRun.java test/jdk/java/lang/Compare.java test/jdk/testlib/RandomFactory.java test/jdk/java/lang/Long/BitTwiddle.java test/jdk/java/util/concurrent/atomic/Lazy.java test/jdk/java/util/concurrent/atomic/AtomicUpdaters.java test/jdk/java/util/concurrent/ConcurrentMap/ConcurrentModification.java test/jdk/java/util/zip/DeflaterClose.java test/jdk/java/util/zip/InflaterClose.java test/jdk/java/util/zip/DataDescriptorIgnoreCrcAndSizeFields.java test/jdk/java/util/zip/DataDescriptorSignatureMissing.java test/jdk/java/util/zip/GZIP/GZIPInputStreamAvailable.java test/jdk/java/util/zip/GZIP/BasicGZIPInputStreamTest.java test/jdk/java/util/zip/ZipOutputStream/CloseWrappedStream.java test/jdk/java/util/zip/ZipInputStream/Zip64DataDescriptor.java test/jdk/java/util/zip/ZipJUnitAll.java test/jdk/junit/JUnitApiProbe.java test/jdk/junit/MetalJUnit.java test/jdk/junit/PatternProbe.java test/jdk/junit/FormatProbe.java test/jdk/junit/AssertMsgProbe.java test/jdk/junit/NestedClinitProbe.java test/jdk/junit/SampleTest.java test/jdk/java/lang/String/RegionMatches.java test/jdk/java/util/StringTokenizer/NextTokenWithNullDelimTest.java test/jdk/junit/LambdaAdaptProbe.java test/jdk/java/util/regex/SplitWithDelimitersTest.java test/jdk/java/lang/Math/IntegralPowTest.java test/jdk/junit/AnnoProxyProbe.java test/jdk/junit/HighLocalThrowProbe.java test/jdk/junit/DupOptionProbe.java test/jdk/junit/AnnoSlotProbe.java test/jdk/junit/DupBisectProbe.java test/jdk/junit/MixinProbe.java test/jdk/junit/FieldSlotProbe.java test/jdk/junit/AnnoClassArrayProbe.java test/jdk/junit/ArgGroupProbe.java test/jdk/junit/ParseOptProbe.java test/jdk/junit/NestedEnumProbe.java test/jdk/junit/GvrProbe.java test/jdk/junit/BannerProbe.java test/jdk/junit/PicoDirect.java test/jdk/junit/AsListProbe.java test/jdk/junit/TreeProbe.java test/jdk/junit/ResourceProbe.java test/jdk/junit/CaptureProbe.java test/jdk/junit/AssignableProbe.java test/jdk/junit/StreamProbe.java test/jdk/junit/ServiceLoaderProbe.java test/jdk/junit/UsageProbe.java test/jdk/junit/TextProbe.java test/jdk/junit/ParameterProbe.java test/jdk/junit/Lambda4Probe.java test/jdk/junit/CtorRefFieldProbe.java test/jdk/junit/CaseFoldProbe.java test/jdk/junit/BitwiseRmwProbe.java test/jdk/junit/ClinitOrderProbe.java test/jdk/junit/ConstantDescProbe.java test/jdk/junit/SecurityProbe.java test/jdk/junit/DigestProbe.java test/jdk/java/security/MessageDigest/ArgumentSanity.java test/jdk/junit/SecureRandomProbe.java test/jdk/junit/MacProbe.java test/jdk/junit/SecretKeyFactoryProbe.java test/jdk/junit/BigMathProbe.java test/jdk/junit/SbProbe.java test/jdk/java/math/MathJtregAll.java test/jdk/java/math/BigDecimal/ToPlainStringTests.java test/jdk/java/math/BigDecimal/StrippingZerosTest.java test/jdk/java/math/BigDecimal/RangeTests.java test/jdk/java/math/BigDecimal/FloatDoubleValueTests.java test/jdk/junit/TraceProbe.java test/jdk/junit/EmptySentinelProbe.java test/jdk/junit/SynthNameProbe.java test/jdk/junit/ArchiveProbe.java test/jdk/junit/BoxCacheProbe.java test/jdk/junit/CharProbe.java test/jdk/junit/LazyModsProbe.java test/jdk/junit/TimeUnitProbe.java test/jdk/junit/CollectionsProbe.java test/jdk/junit/SortPrimProbe.java test/jdk/junit/MinValueProbe.java test/jdk/junit/RecordFpProbe.java test/jdk/junit/RecordUtf16Probe.java test/jdk/junit/SbFpProbe.java test/jdk/junit/SbTextProbe.java test/jdk/junit/SerLambdaProbe.java test/jdk/junit/CmpProbe.java test/jdk/junit/WrapProbe.java test/jdk/junit/UnsafeAccessProbe.java test/jdk/junit/UnsafeAtomicProbe.java test/jdk/junit/ComponentTypeProbe.java test/jdk/junit/UnsafeAll.java test/jdk/junit/VarHandleProbe.java test/jdk/junit/ByteViewProbe.java test/jdk/junit/ArrayElemProbe.java test/jdk/junit/TreeifyProbe.java test/jdk/junit/RandomFpProbe.java test/jdk/junit/PrintWriterProbe.java test/jdk/junit/CatchDeniedProbe.java test/jdk/junit/LocaleProbe.java test/jdk/junit/JlaProbe.java test/jdk/junit/ParkProbe.java test/jdk/junit/ItlInheritProbe.java test/jdk/junit/AtomicRaceProbe.java test/jdk/junit/VolatileLitmusProbe.java test/jdk/junit/LockProbe.java test/jdk/junit/ChmRaceProbe.java test/jdk/junit/TlrProbe.java test/jdk/junit/MethodRefUnboxProbe.java test/jdk/junit/CslmRaceProbe.java test/jdk/junit/RandomProbe.java test/jdk/junit/FunctionProbe.java test/jdk/junit/ExecutorProbe.java test/jdk/junit/DecimalFormatProbe.java test/jdk/junit/PatternSwitchProbe.java test/jdk/junit/NumberFormatProbe.java test/jdk/junit/ScannerProbe.java test/jdk/junit/InheritedStaticProbe.java test/jdk/junit/MethodRefBoxFloatProbe.java test/jdk/junit/ReaderProbe.java test/jdk/junit/NioBufferProbe.java test/jdk/junit/OobMessageProbe.java test/jdk/junit/CharsetIdentityProbe.java test/jdk/junit/Utf16PrintProbe.java test/jdk/junit/ConcatUtf16Probe.java test/jdk/junit/ZipNamesProbe.java test/jdk/junit/CarrierLocalProbe.java test/jdk/junit/SecurityPropsProbe.java test/jdk/junit/InetAddrProbe.java test/jdk/junit/NetStaticsProbe.java test/jdk/junit/ThrowableToStringProbe.java test/jdk/junit/SystemLoggerProbe.java test/jdk/junit/StackWalkerProbe.java test/jdk/junit/ScopedValueProbe.java test/jdk/junit/JavaTimeProbe.java test/jdk/junit/DateProbe.java test/jdk/junit/DateFormatProbe.java test/jdk/junit/LocaleSymbolsProbe.java test/jdk/junit/BreakIteratorProbe.java test/jdk/junit/CharNameProbe.java test/jdk/junit/NormalizerProbe.java test/jdk/junit/MethodTypeProbe.java test/jdk/junit/MemberNameProbe.java test/jdk/junit/MhInvokeProbe.java test/jdk/junit/MethodHandleProbe.java test/jdk/junit/MhSpinProbe.java test/jdk/junit/IndyProbe.java test/jdk/junit/StaleBlockedProbe.java test/jdk/junit/CallerSensitiveProbe.java test/jdk/junit/LoaderProbe.java test/jdk/junit/UrlProbe.java test/jdk/junit/CodeSourceProbe.java test/jdk/junit/SpawnRaceProbe.java test/jdk/junit/ArenaChurnProbe.java test/jdk/junit/ReflectResultProbe.java test/jdk/junit/ConnectFailProbe.java test/jdk/junit/CtorChainTraceProbe.java test/jdk/junit/DeepTraceProbe.java test/jdk/junit/InlineTraceProbe.java test/jdk/junit/JitInlineTraceProbe.java test/jdk/junit/GuardInlineProbe.java test/jdk/junit/ChaInlineProbe.java test/jdk/junit/ImplicitNullProbe.java test/jdk/junit/DeoptProbe.java test/jdk/junit/DeoptGuardProbe.java test/jdk/junit/ChaInheritProbe.java test/jdk/junit/ChaNestProbe.java test/jdk/junit/ImageCheckProbe.java test/jdk/junit/OsrProbe.java test/jdk/junit/InvokeGapProbe.java test/jdk/junit/ThrowableStockProbe.java test/jdk/junit/NullDispatchProbe.java test/jdk/junit/DefaultFrameProbe.java test/jdk/junit/SecuritySetProbe.java test/jdk/junit/StockExceptionProbe.java test/jdk/junit/SemaphoreProbe.java test/jdk/junit/FieldPrimProbe.java test/jdk/junit/UpdaterRaceProbe.java test/jdk/junit/ReflectLookupProbe.java test/jdk/junit/SupertypeProbe.java test/jdk/junit/ClassResourceProbe.java test/jdk/junit/GenericsProbe.java test/jdk/junit/MemberGenericsProbe.java test/jdk/junit/NestingProbe.java test/jdk/junit/MemberToStringProbe.java test/jdk/junit/VirtualInvokeProbe.java test/jdk/junit/WideCallProbe.java test/jdk/junit/InvokeSemanticsProbe.java test/jdk/junit/ReflectArrayProbe.java test/jdk/junit/ParamAnnoProbe.java test/jdk/junit/FieldSemanticsProbe.java test/jdk/junit/AccessRulesProbe.java test/jdk/junit/AccessFlagsProbe.java test/jdk/junit/AnnoDefaultProbe.java test/jdk/junit/RepeatableProbe.java test/jdk/junit/ArrayCovarianceProbe.java test/jdk/junit/AnnoLoadProbe.java test/jdk/junit/AnnoContractProbe.java test/jdk/junit/RecordSealedProbe.java test/jdk/junit/ConstantDescOrderProbe.java test/jdk/junit/ProxyProbe.java test/jdk/junit/ProxyEdgeProbe.java test/jdk/junit/InvokeDefaultProbe.java test/jdk/junit/FileProbe.java test/jdk/junit/ClinitRaceProbe.java test/jdk/junit/FirstCallRaceProbe.java test/jdk/junit/FirstCallRaceStress.java test/jdk/junit/NioFileProbe.java test/jdk/junit/NioReadProbe.java test/jdk/junit/NioAttrProbe.java test/jdk/junit/NioWriteProbe.java test/jdk/junit/IoStreamProbe.java test/jdk/junit/ZipFileProbe.java test/jdk/junit/SuperCallProbe.java test/jdk/junit/TypeCheckProbe.java test/jdk/junit/InflaterProbe.java test/jdk/junit/DeflaterProbe.java test/jdk/junit/WallClockProbe.java test/jdk/junit/ObjectProbe.java test/jdk/junit/LocaleInitProbe.java test/jdk/junit/RuntimeProbe.java test/jdk/junit/WideIincProbe.java test/jdk/junit/WideFrameProbe.java test/jdk/junit/MonitorStateProbe.java test/jdk/junit/ThinLockProbe.java test/jdk/junit/WaitEarlyProbe.java test/jdk/junit/LateSlotProbe.java test/jdk/junit/FpRegProbe.java test/jdk/junit/SelectProbe.java test/jdk/junit/SyncElideProbe.java test/jdk/junit/InterruptWaitProbe.java test/jdk/junit/EngineMessageProbe.java test/jdk/junit/LongBranchProbe.java test/jdk/junit/SecurityExtraProbe.java test/jdk/junit/NetIfProbe.java test/jdk/junit/SockOptProbe.java test/jdk/junit/NativeMissingProbe.java test/jdk/junit/LinkTrapProbe.java test/jdk/junit/ReflectUndenyProbe.java test/jdk/junit/InternalReflectProbe.java test/jdk/junit/ModuleInternalProbe.java test/jdk/junit/SunUtilProbe.java test/jdk/junit/NetLeftoversProbe.java test/jdk/junit/ClinitFailProbe.java test/jdk/junit/NetWwwProbe.java test/jdk/junit/NetTcpProbe.java test/jdk/junit/AbsentSuperProbe.java test/jdk/junit/VerifyProbe.java test/jdk/junit/VerifyAccessProbe.java test/jdk/junit/VerifyRulesProbe.java test/jdk/junit/JitFailProbe.java test/jdk/junit/LargeHeapProbe.java test/jdk/junit/OomProbe.java test/jdk/junit/UsbBootProbe.java test/jdk/junit/UsbHubBootProbe.java test/jdk/junit/SecurityStockProbe.java test/jdk/junit/LazyVarHandleProbe.java test/jdk/junit/JarVerifyProbe.java test/jdk/junit/SslEngineProbe.java test/jdk/junit/ProbeBatch.java test/jdk/junit/DefaultSpecificProbe.java test/jdk/junit/ArrayAllocDepthProbe.java test/jdk/junit/ArrayTypeIdentityProbe.java test/jdk/junit/IfaceObjectMethodProbe.java test/jdk/junit/AseMessageProbe.java test/jdk/junit/ArraycopyCheckProbe.java test/jdk/junit/NativeArgProbe.java test/jdk/junit/ArithMessageProbe.java test/jdk/junit/ExcMessageRaceProbe.java test/jdk/junit/MulHighProbe.java test/jdk/junit/MergeSpillProbe.java test/jdk/junit/NurseryFillProbe.java test/jdk/junit/StackOverflowProbe.java test/jdk/junit/SqrtProbe.java test/jdk/junit/InstanceOfProbe.java test/jdk/junit/StoreCheckProbe.java test/jdk/junit/Latin1EqualsProbe.java test/jdk/junit/FinalTypeTestProbe.java test/jdk/junit/SharedThrowProbe.java test/jdk/junit/ArraycopyFastProbe.java test/jdk/junit/LiteralEqualsProbe.java test/jdk/junit/OptLambdaProbe.java test/jdk/junit/PretenureProbe.java test/jdk/junit/IfaceTypeTestProbe.java test/jdk/junit/Junit4Sample.java test/jdk/java/util/zip/ZipFile/EnumerateAfterClose.java test/jdk/java/util/zip/ZipFile/ReleaseInflater.java test/jdk/java/util/zip/ZipFile/ReadAfterClose.java test/jdk/java/util/zip/ZipFile/InvalidCompressedSizeTest.java test/jdk/java/util/zip/ZipFile/ReadLongZipFileName.java test/jdk/java/util/zip/ZipFile/ZipFileCharsetTest.java test/jdk/java/util/zip/ZipFile/DupEntriesGetInputStream.java test/jdk/java/util/zip/Available.java test/jdk/java/util/zip/ZipFile/StreamZipEntriesTest.java test/jdk/java/util/zip/CopyZipFile.java test/jdk/java/util/zip/ZipEntry/MaxZipEntryFieldSizeTest.java test/jdk/java/util/zip/ZipFile/CorruptedZipFiles.java test/jdk/java/util/zip/ZipFile/Zip64SizeTest.java test/jdk/java/util/zip/ZipCoding.java test/jdk/java/util/zip/ZipFile/InvalidBytesInEntryNameOrComment.java test/jdk/java/util/zip/ZipFile/MissingZIP64EntriesTest.java test/jdk/java/util/zip/ZipFile/ReadNonStandardExtraHeadersTest.java test/jdk/java/util/zip/ZipFile/EndOfCenValidation.java test/jdk/java/util/zip/ZipFile/FinalizeInflater.java

# PURGE THE UNNAMED PACKAGE FIRST, for the reason the guest purge exists: an incremental javac never deletes
# the .class of a REMOVED source, and registerTree bakes every .class under out/. Probes and JDK tests are the
# only unnamed-package classes, so out/'s root holds nothing this rule does not recompile. MEASURED: a stale
# out/RetiredProbe.class grew the image by 904 bytes and its name was in it; the main checkout's image was
# 103,808 bytes larger before a `make clean` (which classes they were is not known). A stale
# class in a src package (vm/, compiler/, ...) does not ship: only its reachable closure is compiled in.
.PHONY: jdktests
jdktests: guest $(JUNIT_JAR)
	rm -f $(OUT)/*.class
	$(JAVAC) -implicit:none -sourcepath '' --patch-module java.base=guestsrc --add-reads java.base=ALL-UNNAMED --add-exports java.base/jdk.internal.misc=ALL-UNNAMED --add-exports java.base/jdk.internal.util=ALL-UNNAMED --add-exports java.base/sun.nio.ch=ALL-UNNAMED -cp $(OUT):$(JUNIT_JAR) -d $(OUT) $(JDKTESTS)
	$(JAVAC) -implicit:none -sourcepath '' -d $(OUT) $(REALJDKTESTS)

# Guest programs compiled against the REAL java.base, so their call sites carry STOCK DESCRIPTORS.
#
# EVERY OTHER TEST IS COMPILED AGAINST THE OVERLAYS, and that is exactly what these exist to get around.
# With --patch-module, javac resolves each call against guestsrc -- so where an overlay is MISSING a stock
# member, javac quietly finds another route and the gap becomes invisible: a `sb.append(1.5)` with no
# append(double) autoboxes to append(Object) and prints the right answer.  Compiled without the patch, javac
# emits append:(D), which is the descriptor a PRE-COMPILED caller really uses -- the stock java.base classes
# in the image and every class in the RAMFS jars, none of which ever saw guestsrc.
#
# That population is where the overlay-drops-stock-members trap actually bites (counted in CLAUDE.md up to a
# twelfth instance), and `make overlaycheck` finds those by SCANNING while nothing EXECUTED one until these.
# Keep them tiny and add a member only once it has been measured: every line here is compiled against the
# real JDK and so can reference something this VM genuinely lacks.
REALJDKTESTS ?= test/realjdk/StockDescProbe.java
.PHONY: realjdktests
realjdktests: jdktests

# M4: external "plugin" classes compiled into ramfs/plugins/ (a generated, gitignored subtree) -- NOT into the
# classDir (out/). On the metal they exist ONLY as files the guest reads + defineClass'es at runtime, never
# reachable by name via forName. Compiled with plain javac (seed JDK) since they're dependency-free.
PLUGINSRC := $(shell find plugins-src -name '*.java' 2>/dev/null)
.PHONY: plugins
plugins:
	@if [ -n "$(PLUGINSRC)" ]; then mkdir -p ramfs/plugins && $(JAVAC) -d ramfs/plugins $(PLUGINSRC); fi

# The classpath jar: an ordinary Java program compiled OUTSIDE the classDir (out/) and packaged with the seed
# JDK's `jar` tool into ramfs/lib/app.jar. It is deliberately NOT embedded as a class -- on the metal it exists
# only inside the archive, and /etc/init's `classpath=` line is what makes it loadable (vm/JarFs).
# `--date` pins every entry's timestamp. Without it each `make image` stamped the build's clock into the jar,
# so two builds of one commit differed in ten bytes of the RAMFS and nothing else (measured 2026-10-23).
JARDATE := 2026-01-01T00:00:00Z
JARSRC := $(shell find jarsrc -name '*.java' 2>/dev/null)
JARCLASSES := $(OUT)/../.appjar
.PHONY: appjar
appjar: guest
	@if [ -n "$(JARSRC)" ]; then \
	  rm -rf $(JARCLASSES) && mkdir -p $(JARCLASSES) ramfs/lib && \
	  $(JAVAC) -implicit:none -sourcepath '' --patch-module java.base=guestsrc --add-reads java.base=ALL-UNNAMED -cp $(OUT) -d $(JARCLASSES) $(JARSRC) && \
	  jar --create --date=$(JARDATE) --file ramfs/lib/app.jar --main-class app.Main -C $(JARCLASSES) . && \
	  ls -l ramfs/lib/app.jar; fi

# Programs the web server's /run page runs (demo/RunProgram, probed by demo/RunProbe): a jar whose classes refer
# to each other in both directions, a lone default-package class file, and bench.jar -- the stop-poll cost
# benchmark, whose bench/PollLoops is MADE from guestsrc/demo/PollLoops.java by changing only its package line,
# so the polled copy and the image's unpolled one are the same bytecode. Like app.jar they are compiled
# OUTSIDE the classDir with the plain seed JDK and staged into the RAMFS at /run/, so on the metal they exist only
# as bytes a program hands to defineClass -- the same bytes an upload or a download delivers.
RUNSRC := $(shell find runsrc -name '*.java' 2>/dev/null)
RUNCLASSES := $(OUT)/../.runprogs
.PHONY: runprogs
runprogs:
	@if [ -n "$(RUNSRC)" ]; then \
	  rm -rf $(RUNCLASSES) && mkdir -p $(RUNCLASSES)/jar $(RUNCLASSES)/single ramfs/run && \
	  $(JAVAC) -d $(RUNCLASSES)/jar $(shell find runsrc/jar -name '*.java' 2>/dev/null) && \
	  $(JAVAC) -d $(RUNCLASSES)/single $(shell find runsrc/single -name '*.java' 2>/dev/null) && \
	  jar --create --date=$(JARDATE) --file ramfs/run/hello.jar --main-class hello.Main -C $(RUNCLASSES)/jar . && \
	  cp $(RUNCLASSES)/single/Hello.class ramfs/run/Hello.class && \
	  mkdir -p $(RUNCLASSES)/bench-src/bench $(RUNCLASSES)/bench && \
	  sed 's/^package demo;/package bench;/' guestsrc/demo/PollLoops.java > $(RUNCLASSES)/bench-src/bench/PollLoops.java && \
	  $(JAVAC) -d $(RUNCLASSES)/bench $(shell find runsrc/bench -name '*.java' 2>/dev/null) $(RUNCLASSES)/bench-src/bench/PollLoops.java && \
	  jar --create --date=$(JARDATE) --file ramfs/run/bench.jar --main-class bench.Main -C $(RUNCLASSES)/bench .; fi

# The JUnit API + engine, staged into the RAMFS so the guest can load it at RUNTIME. Deliberately a COPY of
# the host jar rather than anything compiled into the image: on the metal these classes exist only inside the
# archive, exactly like app.jar, and /etc/init's `classpath=` is what makes them loadable.
.PHONY: junitjar
junitjar: $(JUNIT_JAR)
	@mkdir -p ramfs/lib && cp $(JUNIT_JAR) ramfs/lib/junit.jar && ls -l ramfs/lib/junit.jar

image: build jdktests realjdktests plugins appjar runprogs junitjar
	$(JAVA) --add-opens java.base/java.lang=ALL-UNNAMED --add-opens java.base/java.util=ALL-UNNAMED -cp $(OUT) writer.BuildRuntimeImage $(OUT) $(IMG) $(if $(IMAGE_INIT),--init $(IMAGE_INIT)) $(if $(OPT),--opt '$(OPT)')
	@ls -l $(IMG)

qemu: image
	sh scripts/qemu-check.sh $(IMG)

clean:
	rm -rf $(OUT) $(IMG) $(JARCLASSES) $(RUNCLASSES)
