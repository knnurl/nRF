/* PC preview stand-in for <zephyr/drivers/display.h>: just what src/ui.c uses. */
#ifndef PREVIEW_ZEPHYR_DISPLAY_H
#define PREVIEW_ZEPHYR_DISPLAY_H

#include <zephyr/device.h>

static inline int display_blanking_off(const struct device *dev)
{
	(void)dev;
	return 0;
}

#endif
