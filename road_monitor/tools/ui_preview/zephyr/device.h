/* PC preview stand-in for <zephyr/device.h>: just what src/ui.c uses. */
#ifndef PREVIEW_ZEPHYR_DEVICE_H
#define PREVIEW_ZEPHYR_DEVICE_H

#include <errno.h>
#include <stdbool.h>

struct device {
	int unused;
};

extern const struct device preview_display_dev;

#define DT_CHOSEN(name) 0
#define DEVICE_DT_GET(node) (&preview_display_dev)

static inline bool device_is_ready(const struct device *dev)
{
	(void)dev;
	return true;
}

#endif
