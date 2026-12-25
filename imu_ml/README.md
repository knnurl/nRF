# Offline IMU + TinyML guide (XIAO nRF52840 Sense)

Everything below works without internet. The board's IMU is an
**LSM6DS3TR-C** (Zephyr driver `st,lsm6dsl`, node label `lsm6ds3tr_c`, I2C).
Driver units: accelerometer in **m/s²**, gyro in **rad/s**.

## What is on disk

| Path | What it is |
|---|---|
| `nRF/imu_test` | IMU sanity test; LED shows orientation, no PC needed. **Verified on the board.** |
| `nRF/lsm6dsl` | Zephyr's LSM6DSL sample. **Fails on this board as is** (IMU starts at boot; see Gotchas) |
| `nRF/imu_ml` | Data logger + numpy-trained classifier (this folder). Builds; not yet run on the board |
| `nRF/tflm_hello` | TensorFlow Lite Micro `hello_world` (sine model). Builds; not yet run on the board |
| `nRF/modules/tflite-micro` | TFLite Micro library, pinned to the SDK revision `fcc760af` |
| `nRF/ml_downloads/magic_wand_data` | Magic-wand gesture dataset (wing / ring / slope / negative) |
| `3.4.3/zephyr/samples/modules/tflite-micro/magic_wand` | Gesture CNN sample + its training scripts |
| Python 3.10 | numpy, scipy, matplotlib, pyserial, pandas, scikit-learn, TensorFlow 2.22 |

## Basics you will repeat

- **Build:** nRF Connect sidebar → pick the app → board `xiao_ble/nrf52840/sense`,
  no devicetree overlay → Build. Use **pristine** after changing CMake, Kconfig,
  overlays or `model.h`.
- **Flash:** double-tap the reset button (a USB drive appears), then Flash, or copy
  `build/<app>/zephyr/zephyr.uf2` onto the drive.
- **Find the serial port:** `python -m serial.tools.list_ports -v`. The bootloader
  and your app show up as **different** ports: the app is the one with
  `VID:PID=2FE3:...` (here COM38); `2886:0045` (here COM37) is the bootloader.
  The examples below say `COM5`: use your app's port.
- **Watch serial output:** `python -m serial.tools.miniterm COM5` (Ctrl+] quits),
  or the nRF Serial Terminal in VS Code. Only one program can hold the port.

## Step 1 - Is the IMU alive? (`imu_test`)

Flash it, then unplug from the PC if you like (battery works).

| LED | Meaning |
|---|---|
| red / green / blue | gravity is mostly along X / Y / Z (flat on the table = blue) |
| white | rotating faster than 200 °/s |
| blinking red | sensor failed to start (the serial port repeats the reason every second) |

The LED comes on about 1 s after boot (the IMU takes ~0.5 s to answer; see Gotchas).
On USB it also prints accel and gyro at 10 Hz. Flat and still you should see
z ≈ +9.8 and gyro ≈ 0. If z is ≈ −9.8 the board is upside down: that is correct.
Tilted, the three accel values share the 9.8: √(x² + y² + z²) ≈ 9.6–9.8 is normal.
A steady gyro offset of 0.02–0.07 rad/s at rest is normal sensor bias (measured
on this board); subtract it if you integrate the gyro.

## Step 2 - Your own gesture classifier (`imu_ml`)

The firmware prints one CSV line per sample at 50 Hz: `ax,ay,az,gx,gy,gz`.
Lines starting with `#` are messages, not data.

1. **Flash `imu_ml`** (no `src/model.h` yet, so it only logs).
2. **Record data**, from `imu_ml/ml/`:
   ```
   python capture.py COM5 idle 10
   python capture.py COM5 wave 10
   python capture.py COM5 circle 10
   ```
   Each call counts down 3 s, then records for 10 s into `data/<label>_<n>.csv`.
   Repeat each label **at least 3 times**. Vary how you do it (speed, hand, grip).
   Always include an `idle`/`nothing` class, or the model has to pick a gesture
   even when you do nothing.
3. **Train:** `python train.py`. It prints train and test accuracy and a confusion
   matrix, and writes `src/model.h`.
4. **Pristine build + flash `imu_ml` again.** Now it also prints `# pred: wave 0.97`
   every 0.5 s and lights the LED by class (colours per label in `COLOURS` in `ml/train.py`;
   unlisted labels show white).

### How the model works

- **Window:** the last 100 samples (2 s), a new decision every 25 samples (0.5 s).
- **Features:** per sample, the magnitudes |a| = √(ax²+ay²+az²) and |g| (same for the
  gyro); over the window, mean, std, min and max of each, then log = 8 numbers.
  Magnitudes do not change when the board is rotated, so the model judges *how much*
  it moves, not *which way it points*. With per-axis features it learned pose
  shortcuts ("gravity on Z = handheld"). The log matters because the values
  span 0.001 (still) to 10+ (shake); without it, still and handheld looked alike.
  Trade-off: direction is gone, so e.g. side-to-side vs up-down shaking look the
  same. Directional gestures need some per-axis features back.
- **Classifier:** standardise each feature, then softmax regression
  (`logits = W·z + b`). It is 8 × N weights, so it fits easily on any MCU.
- **Test split is by recording, not by window.** Windows overlap, so two windows
  from one recording are almost identical; mixing them would fake a high score.

### Reading the results

- **Test score much lower than train:** too little or too uniform data. Record more, with more variety.
- **Two gestures confused:** their mean/std/min/max look alike. Add a feature that
  separates them (see exercises), or make the gestures more different.
- **Works on the PC test, wrong on the board:** the features in `src/main.c` and
  `ml/train.py` no longer match, or you skipped the pristine build.

### Exercises

1. Add a 5th feature per magnitude (e.g. mean absolute change between samples,
   which captures shakiness). Change **both** `features()` functions and `N_FEATURES`.
2. Only change the LED when `prob` > 0.8; otherwise show nothing.
3. Train a scikit-learn model on the same features and compare:
   ```python
   from sklearn.ensemble import RandomForestClassifier
   import train as t
   labels, per_file = t.load()
   (Xtr, ytr), (Xte, yte) = t.split(per_file, len(labels))
   print(RandomForestClassifier().fit(Xtr, ytr).score(Xte, yte))
   ```
   Random forests are hard to export to C by hand; that is why the firmware uses
   a linear model.

## Step 3 - TensorFlow Lite Micro

### 3a. Check that TFLM runs: `tflm_hello`

Build + flash, then open the serial port: it prints x/y values of a sine wave
that a tiny neural net computes on the chip. Its `CMakeLists.txt` adds
`../modules/tflite-micro` through `EXTRA_ZEPHYR_MODULES`. Copy those lines into
any app that needs TFLM, together with `CONFIG_CPP=y`, `CONFIG_STD_CPP17=y` and
`CONFIG_TENSORFLOW_LITE_MICRO=y` in `prj.conf`.

### 3b. Your own neural net on your own data

The same `data/*.csv` files work for a Keras model. The outline:

1. Load windows of raw samples (shape `(100, 6)`) instead of 8 features.
2. Small model: `Conv1D(8, 5) → MaxPool → Conv1D(16, 5) → GlobalAvgPool → Dense(N, softmax)`.
3. Convert with full int8 quantisation:
   ```python
   conv = tf.lite.TFLiteConverter.from_keras_model(model)
   conv.optimizations = [tf.lite.Optimize.DEFAULT]
   conv.representative_dataset = lambda: ([x[None].astype("float32")] for x in Xtr[:200])
   conv.target_spec.supported_ops = [tf.lite.OpsSet.TFLITE_BUILTINS_INT8]
   conv.inference_input_type = conv.inference_output_type = tf.int8
   open("model.tflite", "wb").write(conv.convert())
   ```
4. Turn it into a C array (Windows has no `xxd`):
   ```python
   b = open("model.tflite", "rb").read()
   open("model_data.cc", "w").write(
       "alignas(16) const unsigned char g_model[] = {" +
       ",".join(str(x) for x in b) + "};\nconst int g_model_len = %d;\n" % len(b))
   ```
5. On the device, copy the structure of `tflm_hello/src/main_functions.cpp`:
   load the model, register only the ops you used (`AddConv2D`, `AddMaxPool2D`,
   `AddMean`, `AddFullyConnected`, `AddSoftmax`, `AddReshape`...), allocate a tensor arena
   (start at 20 KB and lower it until `AllocateTensors()` fails), then
   quantise your window into the input tensor and read the output.

### 3c. The magic-wand sample

`3.4.3/zephyr/samples/modules/tflite-micro/magic_wand` is a gesture CNN
(accelerometer only, 25 Hz, 128-sample windows, wing/ring/slope). To run it:

- It reads an **ADXL345** (`DEVICE_DT_GET_ONE(adi_adxl345)` in
  `src/accelerometer_handler.cpp`). Change that to `st_lsm6dsl` and set the
  IMU sampling frequency in code (the driver starts powered down).
- Copy the sample into `nRF/` first (as for `tflm_hello`), add the UF2 and
  `EXTRA_ZEPHYR_MODULES` lines to its `CMakeLists.txt`.
- Add the IMU start-up fix from Gotchas: copy `imu_test/boards/` into it and call
  `wait_for_imu()` then `device_init()` before the first sensor read.
- The prebuilt model was trained on another board's sensor, so axis directions
  and scaling may not match yours. Expect poor accuracy until you retrain.
- Training: copy `ml_downloads/magic_wand_data/*` into the sample's `train/data/`,
  then run `data_prepare.py`, `data_split.py` and `train.py --model CNN --person false`
  (see `train/README.md`). These scripts were written for TensorFlow 2.0-era APIs
  and have **not** been tested with TensorFlow 2.22; expect to fix a few calls.

## Gotchas (learned the hard way in this repo)

- **The IMU's first I2C transfer after boot hangs.** Measured: the power regulator
  is on at 299 ms uptime, but the first read blocks until the 500 ms I2C timeout;
  after that the chip answers. Started at boot, the LSM6DSL driver fails
  ("failed to reboot device", -EIO) and the device stays not-ready forever
  (`device_init()` cannot be retried). Fix used in `imu_test` and `imu_ml`:
  `zephyr,deferred-init` in `boards/xiao_ble_nrf52840_sense.overlay`, then
  `wait_for_imu()` (poll WHO_AM_I) and `device_init()` in `main()`.
  **Any new IMU app needs the same two pieces**, including `nRF/lsm6dsl`.
- **Messages printed once at boot are lost** on the USB console, because the PC
  opens the port later. Repeat important messages, or use deferred logging
  (`CONFIG_LOG=y`), which buffers until the port opens. Never use
  `CONFIG_LOG_MODE_IMMEDIATE` on the USB console: it hung the board at boot.
- **Debug build:** `imu_test/debug.conf` turns on driver logs. Add it as an extra
  Kconfig fragment in the build configuration (or `-- -DEXTRA_CONF_FILE=debug.conf`).
- **Never sleep in a GPIO callback or sensor trigger handler.** They run in
  interrupt context; `k_msleep()` there hangs the board.
- **Pristine build after `train.py`.** CMake only checks for `src/model.h` when it
  configures. (An earlier version used `__has_include`, which ccache cached wrongly.)
- **Close the serial monitor before `capture.py`**, or the port is busy.
- **Gyro is rad/s, not °/s.** Multiply by 57.3 for degrees.
- **`M_PI` is not defined** with Zephyr's strict C17 + picolibc. Define your own constant.
- **No XIAO debugger:** flashing is always double-tap reset + UF2.
- **The LSM6DSL driver starts with both sensors off** (ODR = 0). Set
  `SENSOR_ATTR_SAMPLING_FREQUENCY` before reading, or you get zeros.

## Re-downloading (needs internet)

```
git clone https://github.com/zephyrproject-rtos/tflite-micro.git modules/tflite-micro
git -C modules/tflite-micro checkout fcc760af130f3a595b5802cdebcc77461e54f382
curl -L -o data.tar.gz http://download.tensorflow.org/models/tflite/magic_wand/data.tar.gz
python -m pip install tensorflow scikit-learn pandas
```
