/*
 * Copyright (c) 2016 Intel Corporation
 *
 * SPDX-License-Identifier: Apache-2.0
 */

#include <stdio.h>
#include <zephyr/kernel.h>
#include <zephyr/drivers/gpio.h>

/* 1000 msec = 1 sec */
#define SLEEP_TIME_MS  		900
#define SLEEP_TIME_MS  		900
#define DURATION_TIME_MS    35

/* The devicetree node identifier for the "led0" alias. */
#define LED0_NODE DT_ALIAS(led0)
#define LED1_NODE DT_ALIAS(led1)

/*
 * A build error on this line means your board is unsupported.
 * See the sample documentation for information on how to fix this.
 */
static const struct gpio_dt_spec led0 = GPIO_DT_SPEC_GET(LED0_NODE, gpios);
static const struct gpio_dt_spec led1 = GPIO_DT_SPEC_GET(LED1_NODE, gpios);

int main(void)
{
	int ret, ret1;
	bool led_state = true;
	bool led_state1 = true;

	if (!gpio_is_ready_dt(&led0)) {
		return 0;
	}

	if(!gpio_is_ready_dt(&led1)) {
		return 0;
	}

	ret = gpio_pin_configure_dt(&led0, GPIO_OUTPUT_ACTIVE);
	if (ret < 0) {
		return 0;
	}

	ret1 = gpio_pin_configure_dt(&led1, GPIO_OUTPUT_ACTIVE);
	if (ret1 <0) {
		return 0;
	}

	ret1 = gpio_pin_toggle_dt(&led1);

	while (1) {
		if (ret < 0) {
			return 0;
		}

		for(int i=5;i>0;i--) {
			ret = gpio_pin_toggle_dt(&led0);
			if (ret < 0) {
				return 0;
			}
			ret1 = gpio_pin_toggle_dt(&led1);
			if (ret < 0) {
				return 0;
			}
			
			led_state = !led_state;
			led_state1 = !led_state1;
			printf("LED0 state: %s\n", led_state ? "ON" : "OFF");
			printf("LED1 state: %s\n", led_state1 ? "ON" : "OFF");
			k_msleep(DURATION_TIME_MS * i * 2);

			
			ret = gpio_pin_toggle_dt(&led0);
			if (ret < 0) {
				return 0;
			}
			ret1 = gpio_pin_toggle_dt(&led1);
			if (ret < 0) {
				return 0;
			}
			
			led_state = !led_state;
			led_state1 = !led_state1;
			printf("LED0 state: %s\n", led_state ? "ON" : "OFF");
			printf("LED1 state: %s\n", led_state1 ? "ON" : "OFF");
			k_msleep(DURATION_TIME_MS * i);
		}


		for(int i=1;i<6;i++) {
			ret = gpio_pin_toggle_dt(&led0);
			if (ret < 0) {
				return 0;
			}
			ret1 = gpio_pin_toggle_dt(&led1);
			if (ret < 0) {
				return 0;
			}

			k_msleep(DURATION_TIME_MS * i * 2);

			ret = gpio_pin_toggle_dt(&led0);
			if (ret < 0) {
				return 0;
			}
			ret1 = gpio_pin_toggle_dt(&led1);
			if (ret < 0) {
				return 0;
			}

			k_msleep(DURATION_TIME_MS * i);
		}


	}
	return 0;
}


/*
	while (1) {
		ret = gpio_pin_toggle_dt(&led);
		if (ret < 0) {
			return 0;
		}

		led_state = !led_state;
		printf("LED state: %s\n", led_state ? "ON" : "OFF");
		k_msleep(SLEEP_TIME_MS);

		ret = gpio_pin_toggle_dt(&led);
		if (ret < 0) {
			return 0;
		}

		led_state = !led_state;
		printf("LED state: %s\n", led_state ? "ON" : "OFF");
		k_msleep(WAKE_TIME_MS);
	}
	return 0;
}*/