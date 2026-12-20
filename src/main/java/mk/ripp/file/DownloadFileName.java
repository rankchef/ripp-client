package mk.ripp.file;

import java.util.Locale;

public final class DownloadFileName {
    private DownloadFileName() {}

    public static boolean isValid(String name) {
        return name != null && !name.isBlank() && name.length() <= 255 && !name.endsWith(".") && !name.endsWith(" ")
                && name.chars().noneMatch(c -> c < 32 || "<>:\"/\\|?*".indexOf(c) >= 0)
                && !name.split("\\.", 2)[0].stripTrailing().toUpperCase(Locale.ROOT)
                        .matches("CON|PRN|AUX|NUL|COM[1-9¹²³]|LPT[1-9¹²³]");
    }
}
