package xyz.cirno.pseudodcdimming.xposed;

final class HyperOsVersion {
    private HyperOsVersion() {}

    static boolean isOs4(String version) {
        if ("OS4".equals(version)) return true;
        if (version == null || !version.startsWith("OS4.") || version.length() == 4) return false;
        char minor = version.charAt(4);
        return minor >= '0' && minor <= '9';
    }
}
