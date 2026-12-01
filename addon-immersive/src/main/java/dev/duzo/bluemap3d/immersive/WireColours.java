package dev.duzo.bluemap3d.immersive;

/**
 * Maps a wire's RGB colour to the closest plain vanilla block texture. A model attachment
 * carries textures, not tints, and concrete and terracotta are single flat colours.
 */
final class WireColours {

    private static final String[] NAMES = {
            "white_concrete", "orange_concrete", "magenta_concrete", "light_blue_concrete", "yellow_concrete",
            "lime_concrete", "pink_concrete", "gray_concrete", "light_gray_concrete", "cyan_concrete",
            "purple_concrete", "blue_concrete", "brown_concrete", "green_concrete", "red_concrete", "black_concrete",
            "terracotta", "white_terracotta", "orange_terracotta", "magenta_terracotta", "light_blue_terracotta",
            "yellow_terracotta", "lime_terracotta", "pink_terracotta", "gray_terracotta", "light_gray_terracotta",
            "cyan_terracotta", "purple_terracotta", "blue_terracotta", "brown_terracotta", "green_terracotta",
            "red_terracotta", "black_terracotta"
    };

    /** Average colour of each texture in {@link #NAMES}. */
    private static final int[] COLOURS = {
            0xCFD5D6, 0xE06101, 0xA9309F, 0x2489C7, 0xF1AF15,
            0x5EA918, 0xD5658F, 0x373A3E, 0x7D7D73, 0x157788,
            0x64209C, 0x2D2F8F, 0x603C20, 0x495B24, 0x8E2121, 0x080A0F,
            0x985E43, 0xD1B2A1, 0xA15325, 0x95586C, 0x716C89,
            0xBA8523, 0x677534, 0xA14E4E, 0x392A23, 0x876A61,
            0x565B5B, 0x764656, 0x4A3B5B, 0x4D3323, 0x4C532A,
            0x8F3D2E, 0x251610
    };

    private WireColours() {
    }

    /** @return the texture id, e.g. {@code minecraft:block/gray_concrete}, closest to {@code rgb} */
    static String texture(int rgb) {
        int best = 0;
        long bestDistance = Long.MAX_VALUE;
        for (int i = 0; i < COLOURS.length; i++) {
            long distance = distance(rgb, COLOURS[i]);
            if (distance < bestDistance) {
                bestDistance = distance;
                best = i;
            }
        }
        return "minecraft:block/" + NAMES[best];
    }

    private static long distance(int a, int b) {
        long red = ((a >> 16) & 0xFF) - ((b >> 16) & 0xFF);
        long green = ((a >> 8) & 0xFF) - ((b >> 8) & 0xFF);
        long blue = (a & 0xFF) - (b & 0xFF);
        return 2 * red * red + 4 * green * green + 3 * blue * blue;
    }
}
