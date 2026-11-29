#!/bin/bash
# EspressoMachine approval-style test suite.
#
# Usage:
#   ./tests/run.sh            — run all tests, exit 1 if any fail
#   ./tests/run.sh --approve  — overwrite approved/ with fresh output (capture new goldens)
#   ./tests/run.sh <name>     — run a single test by name
#
# Tests compare generated .ll files (and Blink.hex) against approved/ snapshots.
# When a test fails, the diff is printed so you can see exactly what changed.

set -euo pipefail
cd "$(dirname "$0")/.."           # run from repo root

APPROVE=false
FILTER=""
for arg in "$@"; do
    [[ "$arg" == "--approve" ]] && APPROVE=true || FILTER="$arg"
done

TOOL_JAR="teavm-backend/llvm/target/espressomachine-teavm-ir-dumper-0.1.0-SNAPSHOT.jar"
TJ="java -jar $TOOL_JAR"
APPROVED_DIR="tests/approved"
ACTUAL_DIR="tests/actual"
API_CLASSES="runtime/api/target/classes"

mkdir -p "$APPROVED_DIR" "$ACTUAL_DIR"

PASS=0; FAIL=0; SKIP=0

# ------------------------------------------------------------------
# Helpers
# ------------------------------------------------------------------

# Ensure the EspressoMachine JAR is built.
ensure_jar() {
    if [[ ! -f "$TOOL_JAR" ]]; then
        echo "[setup] Building EspressoMachine JAR..."
        (cd teavm-backend/llvm && mvn package -q)
    fi
}

# Compile all examples (and runtime API) via Maven once per run.
ensure_examples_compiled() {
    if [[ ! -d "$API_CLASSES" ]]; then
        mvn compile -q -f examples/pom.xml
    fi
}

# compare actual vs approved file; print diff on mismatch.
# Line endings are normalized (CRLF/CR -> LF) so the comparison is agnostic to
# whether avr-objcopy or a checkout produced \r\n vs \n.
check() {
    local name="$1" actual="$2" approved="$3"
    if $APPROVE; then
        cp "$actual" "$approved"
        echo "  APPROVED"
        return 0
    fi
    if diff -u <(tr -d '\r' < "$approved") <(tr -d '\r' < "$actual") > /dev/null 2>&1; then
        echo "  PASS"
        PASS=$((PASS + 1))
        return 0
    else
        echo "  FAIL"
        diff -u <(tr -d '\r' < "$approved") <(tr -d '\r' < "$actual") | head -60
        FAIL=$((FAIL + 1))
        return 1
    fi
}

# Run an emit-llvm test: generate .ll via CLI and compare against golden.
run_ll_test() {
    local name="$1" classpath="$2" entry="$3"
    [[ -n "$FILTER" && "$name" != "$FILTER" ]] && { SKIP=$((SKIP + 1)); return 0; }
    echo "[$name]"
    local actual="$ACTUAL_DIR/${name}.ll"
    local approved="$APPROVED_DIR/${name}.ll"
    $TJ emit-llvm --cp "$classpath" "$entry" -o "$actual" > /dev/null 2>&1 || {
        echo "  ERROR: emit-llvm failed"
        FAIL=$((FAIL + 1))
        return 1
    }
    check "$name" "$actual" "$approved"
}

# Run a full build test: generate HEX via CLI build and compare against golden.
run_hex_test() {
    local name="$1" classpath="$2" entry="$3" approved_hex="$4"
    [[ -n "$FILTER" && "$name" != "$FILTER" ]] && { SKIP=$((SKIP + 1)); return 0; }
    echo "[$name]"
    local build_dir="$ACTUAL_DIR/${name}-build"
    $TJ build --cp "$classpath" "$entry" --target atmega328p --output "$build_dir" \
        > /dev/null 2>&1 || {
        echo "  ERROR: build failed"
        FAIL=$((FAIL + 1))
        return 1
    }
    local actual_hex="$build_dir/${entry}.hex"
    if [[ -f "$actual_hex" ]]; then
        check "$name" "$actual_hex" "$approved_hex"
    else
        echo "  ERROR: ${entry}.hex not produced"
        FAIL=$((FAIL + 1))
    fi
}

# Build a program and echo its flash size (avr-size "text" column =
# .vectors + .text + .data). Requires the AVR toolchain, which the build
# itself already depends on.
build_and_size() {
    local name="$1" classpath="$2" entry="$3"
    local build_dir="$ACTUAL_DIR/${name}-build"
    $TJ build --cp "$classpath" "$entry" --target atmega328p --output "$build_dir" \
        > /dev/null 2>&1 || return 1
    [[ -f "$build_dir/${entry}.elf" ]] || return 1
    avr-size "$build_dir/${entry}.elf" | awk 'NR==2 { print $1 }'
}

# Run a size test: build the program and assert its flash size.
run_size_test() {
    local name="$1" classpath="$2" entry="$3" expected="$4"
    [[ -n "$FILTER" && "$name" != "$FILTER" ]] && { SKIP=$((SKIP + 1)); return 0; }
    echo "[$name]"
    local actual
    actual=$(build_and_size "$name" "$classpath" "$entry") || {
        echo "  ERROR: build failed"
        FAIL=$((FAIL + 1))
        return 1
    }
    if [[ "$actual" == "$expected" ]]; then
        echo "  PASS (text = $actual bytes)"
        PASS=$((PASS + 1))
    else
        echo "  FAIL (expected text = $expected, got $actual)"
        FAIL=$((FAIL + 1))
    fi
}

# Run a parity size test: build two programs and assert they produce the
# same flash size. Used to verify zero-overhead abstractions (an OOP program
# must compile to exactly the same size as its imperative equivalent).
run_size_parity_test() {
    local name="$1" cp_a="$2" entry_a="$3" cp_b="$4" entry_b="$5"
    [[ -n "$FILTER" && "$name" != "$FILTER" ]] && { SKIP=$((SKIP + 1)); return 0; }
    echo "[$name]"
    local size_a size_b
    size_a=$(build_and_size "${name}-a" "$cp_a" "$entry_a") || {
        echo "  ERROR: build of $entry_a failed"
        FAIL=$((FAIL + 1))
        return 1
    }
    size_b=$(build_and_size "${name}-b" "$cp_b" "$entry_b") || {
        echo "  ERROR: build of $entry_b failed"
        FAIL=$((FAIL + 1))
        return 1
    }
    if [[ "$size_a" == "$size_b" ]]; then
        echo "  PASS ($entry_a == $entry_b == $size_a bytes)"
        PASS=$((PASS + 1))
    else
        echo "  FAIL ($entry_a = $size_a, $entry_b = $size_b — abstraction added $((size_b - size_a)) bytes)"
        FAIL=$((FAIL + 1))
    fi
}

# Run a Maven test: compile + run JUnit tests for one module inside the reactor.
run_mvn_test() {
    local name="$1" module="$2"
    [[ -n "$FILTER" && "$name" != "$FILTER" ]] && { SKIP=$((SKIP + 1)); return 0; }
    echo "[$name]"
    local log="$ACTUAL_DIR/${name}.txt"
    if mvn test -q -f examples/pom.xml -pl "$module" --also-make > "$log" 2>&1; then
        echo "  PASS"
        PASS=$((PASS + 1))
    else
        echo "  FAIL"
        tail -40 "$log"
        FAIL=$((FAIL + 1))
    fi
}

# ------------------------------------------------------------------
# Test cases
# ------------------------------------------------------------------

ensure_jar
ensure_examples_compiled

# Phase 1: arithmetic
run_ll_test "add" \
    "examples/add/target/classes" \
    "Add"

# Phase 1: arithmetic — multiply and divide (90% of value)
# IR test: confirms mul i32 + sdiv i32 are emitted by the transform.
# Hex test: confirms __divsi3 from intdiv.ll resolves at link time.
run_ll_test "percent" \
    "examples/percent/target/classes" \
    "Percent"

run_hex_test "percent-hex" \
    "examples/percent/target/classes" \
    "Percent" \
    "$APPROVED_DIR/percent.hex"

# Phase 1: control flow — if/else, while loop, PHI node
run_ll_test "controlflow" \
    "examples/controlflow/target/classes" \
    "ControlFlow"

# Phase 2: object model — struct type, getelementptr, instance methods
run_ll_test "counter" \
    "examples/objects/target/classes" \
    "Counter"

# Phase 3: memory model — stack alloca, static global, escape error
run_ll_test "memory" \
    "examples/memory/target/classes" \
    "MemoryTest"

# Phase 4: AVR intrinsics — GPIO MMIO inlining, Delay call
run_ll_test "blink" \
    "examples/blink/target/classes:$API_CLASSES" \
    "Blink"

# Phase 4b: Delay.time — TimeUnit fold to __espressomachine_delay_ms
run_ll_test "delay-time" \
    "examples/delay-time/target/classes:$API_CLASSES" \
    "DelayTime"

# Phase 4c: Thread.sleep / TimeUnit.sleep redirected to Delay.delay
run_ll_test "thread-sleep" \
    "examples/thread-sleep/target/classes:$API_CLASSES" \
    "ThreadSleep"

# Phase 5: full pipeline — Java → HEX via ATmega328P target
run_hex_test "blink-hex" \
    "examples/blink/target/classes:$API_CLASSES" \
    "Blink" \
    "$APPROVED_DIR/blink.hex"

# Size: Blink must stay at the documented 272-byte flash image.
run_size_test "blink-size" \
    "examples/blink/target/classes:$API_CLASSES" \
    "Blink" \
    "272"

# Phase 7: OOP Blink — Led class with pin field, on()/off() instance methods
run_ll_test "oop-blink" \
    "examples/oop-blink/target/classes:$API_CLASSES" \
    "OopBlink"

run_hex_test "oop-blink-hex" \
    "examples/oop-blink/target/classes:$API_CLASSES" \
    "OopBlink" \
    "$APPROVED_DIR/oop-blink.hex"

# Size parity: a single Led instance (OopBlinkSingle) must compile to the
# same flash image as the equivalent imperative Blink — zero overhead.
run_size_parity_test "oop-overhead" \
    "examples/blink/target/classes:$API_CLASSES" \
    "Blink" \
    "examples/oop-blink/target/classes:$API_CLASSES" \
    "OopBlinkSingle"

# Mockable Gpio wrapper: AVR path devirtualises gpio.x() to GPIO intrinsics;
# JVM path allows mocking with Mockito + Awaitility for unit testing.
run_ll_test "noise-level-indicator" \
    "examples/noise-level-indicator/target/classes:$API_CLASSES" \
    "NoiseLevelIndicator"

run_mvn_test "noise-level-indicator-jvm" \
    "noise-level-indicator"

# Gpio wrapper showcase: exercises all five wrapper methods, inlined to GPIO
# intrinsics on AVR; JVM path verifies delegation to GPIO and the run() logic.
run_ll_test "gpio-showcase" \
    "examples/gpio-showcase/target/classes:$API_CLASSES" \
    "GpioShowcase"

run_hex_test "gpio-showcase-hex" \
    "examples/gpio-showcase/target/classes:$API_CLASSES" \
    "GpioShowcase" \
    "$APPROVED_DIR/gpio-showcase.hex"

run_mvn_test "gpio-showcase-jvm" \
    "gpio-showcase"

# Enum support: Direction (ordinal, ==, if-else), Pin (custom field)
run_ll_test "enum" \
    "examples/enum/target/classes" \
    "EnumTest"

# Serial: USART0 init inlined, write calls via runtime, println inlined
run_ll_test "serial" \
    "examples/serial/target/classes:$API_CLASSES" \
    "HelloSerial"

run_hex_test "serial-hex" \
    "examples/serial/target/classes:$API_CLASSES" \
    "HelloSerial" \
    "$APPROVED_DIR/serial.hex"

# Echo: available() inlined as RXC0 bit-check, read() inlined as UDR0 load
run_ll_test "echo" \
    "examples/echo/target/classes:$API_CLASSES" \
    "Echo"

run_hex_test "echo-hex" \
    "examples/echo/target/classes:$API_CLASSES" \
    "Echo" \
    "$APPROVED_DIR/echo.hex"

# Arduino-style entry: no main(); setup()/loop() wrapper synthesized
run_ll_test "setup-loop" \
    "examples/setup-loop/target/classes" \
    "ArduinoBlink"

run_hex_test "setup-loop-hex" \
    "examples/setup-loop/target/classes" \
    "ArduinoBlink" \
    "$APPROVED_DIR/setup-loop.hex"

run_ll_test "analog-read" \
    "examples/analog-read/target/classes:$API_CLASSES" \
    "AnalogRead"

run_ll_test "analog-blink" \
    "examples/analog-blink/target/classes:$API_CLASSES" \
    "AnalogBlink"

# Sensor Monitor: analogRead + PWM + Serial + Delay combined
run_ll_test "sensor-monitor" \
    "examples/sensor-monitor/target/classes:$API_CLASSES" \
    "SensorMonitor"

run_hex_test "sensor-monitor-hex" \
    "examples/sensor-monitor/target/classes:$API_CLASSES" \
    "SensorMonitor" \
    "$APPROVED_DIR/sensor-monitor.hex"

# Boxed-null suppression: an ordinary null emits a normal null pointer; a boxed
# primitive whose null does not escape is spliced (no null line); one that also
# escapes as an object is given its own %bn name, which the escape resolves to.
run_ll_test "boxing-null" \
     "examples/boxing-null/target/classes:$API_CLASSES" \
     "BoxingNull"

run_ll_test "pwm-fade" \
    "examples/pwm-fade/target/classes:$API_CLASSES" \
    "PwmFade"

# Random: LCG-based random number generation
run_ll_test "random" \
    "examples/random/target/classes:$API_CLASSES" \
    "RandomExample"

# java.util.Random: intercepted by RandomEmitter, lowered to 48-bit LCG runtime
run_ll_test "java-random" \
    "examples/java-random/target/classes:$API_CLASSES" \
    "JavaRandom"

# java.lang.Math: min/max/abs lowered to LLVM intrinsics, pow/sqrt to external calls
run_ll_test "java-math" \
    "examples/java-math/target/classes:$API_CLASSES" \
    "JavaMath"

run_ll_test "digitalread" \
    "examples/digitalread/target/classes:$API_CLASSES" \
    "DigitalRead"

# map() and constrain() — pure Java, inlined by TeaVM, no AVR intrinsics
run_ll_test "functions" \
    "examples/functions/target/classes:$API_CLASSES" \
    "FunctionsExample"

# Time.millis() — Timer0 overflow counter, non-blocking timing
run_ll_test "millis-blink" \
    "examples/millis-blink/target/classes:$API_CLASSES" \
    "MillisBlink"

# ------------------------------------------------------------------
# System integration test (requires Docker + Node.js + AVR toolchain)
# ------------------------------------------------------------------
# Run the transpiled Java blink program on virtualavr and verify the LED
# blinks by watching pin-state messages over WebSocket.
if [[ -n "${RUN_INTEGRATION_TESTS:-}" || "$FILTER" == "systemtest-blink" ]]; then
    if [[ "$FILTER" == "systemtest-blink" || -z "$FILTER" ]]; then
        echo "[systemtest-blink]"
        if bash tests/systemtest-blink.sh; then
            echo "  PASS"
            PASS=$((PASS + 1))
        else
            echo "  FAIL"
            FAIL=$((FAIL + 1))
        fi
    fi
fi

# Run the Echo program on virtualavr: send bytes to the PTY and verify the AVR
# echoes them back, exercising Serial.available() and Serial.read().
if [[ -n "${RUN_INTEGRATION_TESTS:-}" || "$FILTER" == "systemtest-echo" ]]; then
    if [[ "$FILTER" == "systemtest-echo" || -z "$FILTER" ]]; then
        echo "[systemtest-echo]"
        if bash tests/systemtest-echo.sh; then
            echo "  PASS"
            PASS=$((PASS + 1))
        else
            echo "  FAIL"
            FAIL=$((FAIL + 1))
        fi
    fi
fi

# Run the transpiled Java serial program on virtualavr and verify 'A' (0x41)
# is transmitted over the virtual USART via the WebSocket serialDebug interface.
if [[ -n "${RUN_INTEGRATION_TESTS:-}" || "$FILTER" == "systemtest-serial" ]]; then
    if [[ "$FILTER" == "systemtest-serial" || -z "$FILTER" ]]; then
        echo "[systemtest-serial]"
        if bash tests/systemtest-serial.sh; then
            echo "  PASS"
            PASS=$((PASS + 1))
        else
            echo "  FAIL"
            FAIL=$((FAIL + 1))
        fi
    fi
fi

if [[ -n "${RUN_INTEGRATION_TESTS:-}" || "$FILTER" == "systemtest-analog" ]]; then
    if [[ "$FILTER" == "systemtest-analog" || -z "$FILTER" ]]; then
        echo "[systemtest-analog]"
        if bash tests/systemtest-analog.sh; then
            echo "  PASS"
            PASS=$((PASS + 1))
        else
            echo "  FAIL"
            FAIL=$((FAIL + 1))
        fi
    fi
fi

if [[ -n "${RUN_INTEGRATION_TESTS:-}" || "$FILTER" == "systemtest-digitalread" ]]; then
    if [[ "$FILTER" == "systemtest-digitalread" || -z "$FILTER" ]]; then
        echo "[systemtest-digitalread]"
        if bash tests/systemtest-digitalread.sh; then
            echo "  PASS"
            PASS=$((PASS + 1))
        else
            echo "  FAIL"
            FAIL=$((FAIL + 1))
        fi
    fi
fi

# Run the GpioShowcase program on virtualavr: inject pin 2 HIGH and verify the
# wrapper-driven blink (digitalRead + digitalWrite) toggles pin 13.
if [[ -n "${RUN_INTEGRATION_TESTS:-}" || "$FILTER" == "systemtest-gpio" ]]; then
    if [[ "$FILTER" == "systemtest-gpio" || -z "$FILTER" ]]; then
        echo "[systemtest-gpio]"
        if bash tests/systemtest-gpio.sh; then
            echo "  PASS"
            PASS=$((PASS + 1))
        else
            echo "  FAIL"
            FAIL=$((FAIL + 1))
        fi
    fi
fi

# Run the OopBlink program on virtualavr: two Led objects (class-method call
# transformation) must blink pins 13 and 12 in turn, never both HIGH at once.
if [[ -n "${RUN_INTEGRATION_TESTS:-}" || "$FILTER" == "systemtest-oop-blink" ]]; then
    if [[ "$FILTER" == "systemtest-oop-blink" || -z "$FILTER" ]]; then
        echo "[systemtest-oop-blink]"
        if bash tests/systemtest-oop-blink.sh; then
            echo "  PASS"
            PASS=$((PASS + 1))
        else
            echo "  FAIL"
            FAIL=$((FAIL + 1))
        fi
    fi
fi

# ------------------------------------------------------------------
# Summary
# ------------------------------------------------------------------
echo
if $APPROVE; then
    echo "Goldens approved. Commit tests/approved/ to lock them in."
else
    total=$((PASS + FAIL))
    echo "$PASS/$total passed${SKIP:+, $SKIP skipped}."
    [[ $FAIL -eq 0 ]]   # exit 1 on any failure
fi
