// SPDX-License-Identifier: EPL-2.0
package ijthumbs;

/**
 * The icons of files without a thumbnail, drawn into RGB pixels (no resources, any thread): a
 * neutral tile with a symbol. "error": the file can't be read, "large": the image is too large
 * for the memory, "txt", "roi", "zip".
 */
final class Icons {

	private static final int TILE = 0x8f98a3, PAGE = 0xf7f8fa, LINE = 0x8a939e, RED = 0xd64541, ORANGE = 0xe39a2d, YELLOW = 0xf2c14e,
			DARK = 0x4a525c, WHITE = 0xffffff;

	/* The supersampling in each direction */
	private static final int SS = 3;

	private Icons() {
	}

	/** The icon (size x size RGB pixels). */
	static int[] render(String kind, int size) {
		int[] out = new int[size * size];
		double[] r = new double[3];
		for (int y = 0; y < size; y++) {
			for (int x = 0; x < size; x++) {
				r[0] = r[1] = r[2] = 0;
				for (int sy = 0; sy < SS; sy++) {
					for (int sx = 0; sx < SS; sx++) {
						/* Coordinates 0..1 */
						double u = (x + (sx + 0.5) / SS) / size, v = (y + (sy + 0.5) / SS) / size;
						int c = color(kind, u, v);
						r[0] += c >> 16 & 255;
						r[1] += c >> 8 & 255;
						r[2] += c & 255;
					}
				}
				int n = SS * SS;
				out[y * size + x] = (int) Math.round(r[0] / n) << 16 | (int) Math.round(r[1] / n) << 8 | (int) Math.round(r[2] / n);
			}
		}
		return out;
	}

	/* The color at (u, v): a gray tile (it fits light and dark backgrounds) with the symbol */
	private static int color(String kind, double u, double v) {
		int c = TILE;
		switch (kind) {
			case "error", "large" -> {
				int mark = kind.equals("error") ? RED : ORANGE;
				double dx = u - 0.5, dy = v - 0.5;
				if (dx * dx + dy * dy < 0.25 * 0.25) {
					c = mark;
					/* The exclamation mark */
					if (roundRect(u, v, 0.47, 0.33, 0.53, 0.56, 0.03) || sq(u - 0.5) + sq(v - 0.64) < sq(0.035)) {
						c = WHITE;
					}
				}
			}
			case "txt" -> {
				c = page(u, v, c);
				for (int i = 0; i < 5; i++) {
					double ly = 0.36 + i * 0.09;
					if (v > ly && v < ly + 0.03 && u > 0.34 && u < (i == 4 ? 0.52 : 0.66)) {
						c = LINE;
					}
				}
			}
			case "roi" -> {
				c = page(u, v, c);
				double dx = (u - 0.5) / 0.17, dy = (v - 0.54) / 0.2;
				double d = Math.sqrt(dx * dx + dy * dy);
				/* A dashed outline */
				if (Math.abs(d - 1) < 0.14 && ((int) Math.floor((Math.atan2(dy, dx) + Math.PI) / (Math.PI / 8)) & 1) == 0) {
					c = YELLOW;
				}
			}
			case "zip" -> {
				c = page(u, v, c);
				if (u > 0.46 && u < 0.54 && v > 0.27 && v < 0.62) {
					c = ((int) Math.floor((v - 0.27) / 0.05) & 1) == 0 ? DARK : 0xb0b6bd;
				}
				if (roundRect(u, v, 0.44, 0.62, 0.56, 0.74, 0.02)) {
					c = DARK;
				}
			}
			default -> {
			}
		}
		return c;
	}

	/* A page on the tile */
	private static int page(double u, double v, int c) {
		return roundRect(u, v, 0.28, 0.22, 0.72, 0.8, 0.03) ? PAGE : c;
	}

	private static boolean roundRect(double u, double v, double x0, double y0, double x1, double y1, double r) {
		if (u < x0 || u > x1 || v < y0 || v > y1) {
			return false;
		}
		double cx = Math.min(Math.max(u, x0 + r), x1 - r), cy = Math.min(Math.max(v, y0 + r), y1 - r);
		return sq(u - cx) + sq(v - cy) <= r * r;
	}

	private static double sq(double d) {
		return d * d;
	}
}
