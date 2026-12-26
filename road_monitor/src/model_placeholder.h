/*
 * Used until ml/train.py writes src/model.h from real rides: the detectors
 * run with these defaults (same as ml/features.py DEFAULTS) and there is no
 * road classifier yet (the display shows "no model").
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
