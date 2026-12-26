/*
 * Placeholder model: ml/train.py overwrites this file with one trained on real
 * rides (then rebuild). It always exists, so the build tracks it like any
 * header: a model written later recompiles features.c even in a non-pristine
 * build (with __has_include, Ninja and ccache would not notice a new file).
 *
 * Until then the detectors run with these defaults (ml/features.py DEFAULTS)
 * and there is no road classifier (the display shows "NO MODEL").
 */
#ifndef MODEL_H
#define MODEL_H

#define HAVE_MODEL 0
#define MODEL_SIGNAL_AXES 0
#define MODEL_N_CLASSES 3
#define MODEL_STOP_GYRO_STD 0.02f /* rad/s */
#define MODEL_STOP_RMS 0.008f     /* g */
#define MODEL_POTHOLE_G 2.0f      /* g */

static const char *const model_classes[MODEL_N_CLASSES] = {"smooth", "rough", "gravel"};

#endif
