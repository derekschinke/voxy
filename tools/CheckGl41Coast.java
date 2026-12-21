import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import javax.imageio.ImageIO;

/** Local x24 review for the fixed Mesa shoreline scene. Exit 1 flags pixels, 2 rejects the fixture. */
public class CheckGl41Coast {
    static final List<String> SHOTS = List.of("ridge", "short", "after32", "after64", "restored");
    static final String ROUTE = """
        cmd:gamemode spectator @a+option:hud=hidden+
        cmd:execute in minecraft:overworld run tp @a 16.5 170 6.5 0 20+wait:2+
        tp:16.5,170,6.5,0,20+settle:10,250+frames:16+expect:off+shot:ridge+
        rd:2+frames:16+expect:off+shot:short+frames:16+expect:off+shot:after32+frames:32+expect:off+shot:after64+
        rd:8+frames:16+expect:off+shot:restored
        """;

    record Sample(int sky, int matches, int dark) {
        boolean review(boolean eightChunks) {
            // The starting eight-chunk view includes four real sky pixels in this box.
            return matches > (eightChunks ? 4 : 0) || dark > 0;
        }
    }

    static Sample count(BufferedImage image) {
        if (image == null || image.getWidth() != 854 || image.getHeight() != 480)
            throw new IllegalArgumentException("Expected an 854x480 PNG");
        int sky = image.getRGB(768, 135) & 0xffffff;
        if ((sky & 255) < 200 || (sky >> 16) >= (sky & 255))
            throw new IllegalArgumentException("Sky sample missing at (768,135)");
        int matches = 0, dark = 0;
        for (int x = 720; x <= 751; x++) for (int y = 336; y <= 365; y++) {
            int rgb = image.getRGB(x,y) & 0xffffff;
            if (rgb == sky) matches++;
            if ((rgb & 0xf8f8f8) == 0) dark++;
        }
        return new Sample(sky, matches, dark);
    }

    // Each window lay inside a detached coarse canopy rectangle in the original
    // two-chunk frame. Report the number of windows still filled with green.
    static int canopyWindows(BufferedImage image) {
        int filled = 0;
        for (int[] box : new int[][]{{316,158,341,163},{465,168,473,172},{490,177,515,181}}) {
            int green = 0;
            for (int y = box[1]; y <= box[3]; y++) for (int x = box[0]; x <= box[2]; x++) {
                int rgb = image.getRGB(x,y);
                int g = (rgb >> 8) & 255;
                if (g > ((rgb >> 16) & 255) && g > (rgb & 255)) green++;
            }
            if (green * 10 >= 9 * (box[2] - box[0] + 1) * (box[3] - box[1] + 1)) filled++;
        }
        return filled;
    }

    static boolean check(Path run) throws Exception {
        if (!Files.readString(run.resolve("status.txt")).strip().equals("0") ||
                !Files.readString(run.resolve("test.steps")).strip().equals(ROUTE.strip()))
            throw new IllegalArgumentException("Expected completed shaders-off shoreline route");
        String log = Files.readString(run.resolve("client.log"));
        if (!log.contains("Voxy initialised on OpenGL 4.1 with CPU terrain meshing") ||
                !log.contains("llvmpipe") || !log.contains("terrain passed "))
            throw new IllegalArgumentException("Expected Mesa CPU terrain draw");
        boolean review = false;
        int cursor = 0;
        for (String shot : SHOTS) {
            boolean eight = shot.equals("ridge") || shot.equals("restored");
            String filename = "check-" + shot + ".png";
            int verified = log.indexOf("[ShaderCheck] Verified ", cursor);
            int capture = log.indexOf("Saving screenshots/" + filename + ":", cursor);
            String chunks = (eight ? 8 : 2) + " chunks";
            String camera = "player at (16.5, 170.0, 6.5), yaw 0.0, pitch 20.0, render distance " + chunks + ",";
            if (verified < 0 || verified >= capture ||
                    !log.substring(verified, capture).lines().findFirst().orElseThrow()
                            .matches(".*Verified off in .*overworld.* at " + chunks + ", active=false.*") ||
                    !log.substring(capture).lines().findFirst().orElseThrow().contains(camera))
                throw new IllegalArgumentException("Unexpected camera or Iris state for " + filename);
            cursor = capture + 1;
            var image = ImageIO.read(run.resolve("screenshots").resolve(filename).toFile());
            var sample = count(image);
            int rectangles = canopyWindows(image);
            boolean flagged = sample.review(eight) || rectangles > 0;
            review |= flagged;
            System.out.printf("%s,%s,%06X,%d,%d,%d,%s%n", run.getFileName(), shot, sample.sky,
                    sample.matches, sample.dark, rectangles, flagged ? "review" : "within_control");
        }
        return review;
    }

    public static void main(String[] args) {
        try {
            if (args.length == 0) throw new IllegalArgumentException("Supply one or more shoreline run directories");
            System.out.println("run,shot,sky_rgb,exact_sky,near_black,green_windows,check");
            boolean review = false;
            for (String run : args) review |= check(Path.of(run));
            if (review) System.exit(1);
        } catch (Exception invalid) {
            System.err.println("Invalid shoreline fixture: " + invalid);
            System.exit(2);
        }
    }
}
