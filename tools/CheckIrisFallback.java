import java.io.File;
import java.util.Locale;
import javax.imageio.ImageIO;

/** Read the final image after Iris, with a separate marker for each terrain pass. */
public final class CheckIrisFallback {
    public static void main(String[] files) throws Exception {
        System.out.println("view,width,height,cyanCorner,magenta,red,leftTexture,rightTexture,hillTexture,forestLuma");
        for (String name : files) {
            var file = new File(name);
            var image = ImageIO.read(file);
            int width = image.getWidth(), height = image.getHeight();
            int magenta = 0, cyan = 0, red = 0;
            for (int y = 0; y < height; y++) {
                for (int x = 0; x < width; x++) {
                    int rgb = image.getRGB(x, y);
                    int r = (rgb >> 16) & 255, g = (rgb >> 8) & 255, b = rgb & 255;
                    if (r > 248 && g < 7 && b > 248) magenta++;
                    if (r > 248 && g < 7 && b < 7) red++;
                    if (r < 7 && g > 248 && b > 248 && x < 26 && y < 24) cyan++;
                }
            }
            System.out.printf(Locale.ROOT, "%s,%d,%d,%d,%d,%d,%.2f,%.2f,%.2f,%.2f%n",
                    file.getName().replace("check-", "").replace(".png", ""), width, height, cyan, magenta, red,
                    RidgeCheck.texture(image, .10, .45, .60, .85), RidgeCheck.texture(image, .55, .90, .60, .85),
                    RidgeCheck.texture(image, .63, .76, .48, .56), RidgeCheck.mean(image, .35, .58, .50, .64));
        }
    }
}
