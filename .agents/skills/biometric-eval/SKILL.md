---
name: biometric-eval
description: >-
  Run objective holdout evaluation and real-device pipeline replay for TAKT biometric
  algorithms. Use before and after ANY edit to compute/, protocol/whoop/, or calibration logic.
---

# Biometric Evaluation Gate

Run this workflow before accepting any change to Sleep, Recovery, Strain, Stress, or `DailyRecomputePipeline`.

## Procedure

1. **Record BEFORE metrics** (do not edit blind):
   ```bash
   export JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home
   ./gradlew :app:testDebugUnitTest \
     --tests "dev.takt.app.scenarios.AlgorithmInvariantsAndIdempotencyTest" \
     --tests "dev.takt.app.scenarios.RealDeviceGoldenReplayTest" \
     --rerun-tasks --offline --info | grep -E "SCORECARD|GOLDEN_1HZ|PAIRED_WHOOP|FAILED|BUILD"
   ```
2. **Apply change** following `AGENTS.md` (prefer deleting/simplifying over adding knobs).
3. **Run AFTER metrics & full suite:**
   ```bash
   export JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home
   ./gradlew :app:testDebugUnitTest --offline
   ```
4. **Accept / Reject Criteria:**
   - **Recovery:** Held-out MAE (all nights, including `< 6h`) and bias must improve or stay equal; tier accuracy must not regress.
   - **Strain:** Held-out walking and running MAE must improve or stay equal.
   - **Sleep / Pipeline:** Zero lost nights, identical full vs incremental output, stage/TIB sums intact, `null` semantics preserved.
   - **Stress:** Valid daytime coverage without coupling to `Recovery`, gaps remain empty (not `0.0`).
   - If a new modifier fails to beat the simpler version on held-out data, **revert it**.
