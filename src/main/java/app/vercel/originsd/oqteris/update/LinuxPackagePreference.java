package app.vercel.originsd.oqteris.update;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * Preferred Linux distribution package format detected from os-release metadata
 * and installed package management tools.
 */
public enum LinuxPackagePreference {
    DEB,
    RPM,
    GENERIC;

    private static final Set<String> RPM_DISTRO_IDS = Set.of(
            "fedora", "rhel", "centos", "rocky", "almalinux", "ol", "oracle",
            "scientific", "suse", "opensuse", "opensuse-leap", "opensuse-tumbleweed",
            "opensuse-slowroll", "sles", "sled", "mageia", "mandriva", "openmandriva",
            "amzn", "mariner", "azurelinux", "nobara", "ultramarine", "bazzite",
            "eurolinux", "miraclelinux", "cloudlinux", "virtuozzo", "pclinuxos", "altlinux"
    );

    private static final Set<String> DEB_DISTRO_IDS = Set.of(
            "debian", "ubuntu", "linuxmint", "mint", "pop", "elementary", "zorin",
            "kali", "raspbian", "mx", "antix", "parrot", "tails", "devuan", "deepin",
            "neon", "kubuntu", "xubuntu", "lubuntu", "ubuntustudio", "bodhi",
            "peppermint", "trisquel", "pureos", "armbian", "proxmox", "lmde"
    );

    private static final Set<String> NON_DEB_RPM_DISTRO_IDS = Set.of(
            "arch", "manjaro", "endeavouros", "cachyos", "garuda", "artix",
            "gentoo", "alpine", "void", "nixos", "slackware", "solus", "clear-linux-os"
    );

    /**
     * Detects the preferred Linux package format for the current host environment.
     */
    public static LinuxPackagePreference detectCurrent() {
        for (Path osReleasePath : List.of(Path.of("/etc/os-release"), Path.of("/usr/lib/os-release"))) {
            try {
                if (Files.isReadable(osReleasePath)) {
                    String content = Files.readString(osReleasePath, StandardCharsets.UTF_8);
                    Optional<LinuxPackagePreference> parsed = parseFromOsRelease(content);
                    if (parsed.isPresent()) {
                        return parsed.get();
                    }
                }
            } catch (IOException ignored) {
            }
        }

        return detectFromPackageManagers();
    }

    /**
     * Parses an os-release file payload to determine the Linux package preference.
     */
    static Optional<LinuxPackagePreference> parseFromOsRelease(String content) {
        if (content == null || content.isBlank()) {
            return Optional.empty();
        }

        String id = "";
        String idLike = "";

        for (String rawLine : content.split("\\R")) {
            String line = rawLine.trim();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            int eqIndex = line.indexOf('=');
            if (eqIndex <= 0) {
                continue;
            }
            String key = line.substring(0, eqIndex).trim();
            String value = unquoteOsReleaseValue(line.substring(eqIndex + 1).trim())
                    .toLowerCase(Locale.ROOT);

            if ("ID".equals(key)) {
                id = value;
            } else if ("ID_LIKE".equals(key)) {
                idLike = value;
            }
        }

        if (matchesAnyToken(id, RPM_DISTRO_IDS)) {
            return Optional.of(RPM);
        }
        if (matchesAnyToken(id, DEB_DISTRO_IDS)) {
            return Optional.of(DEB);
        }
        if (matchesAnyToken(idLike, RPM_DISTRO_IDS)) {
            return Optional.of(RPM);
        }
        if (matchesAnyToken(idLike, DEB_DISTRO_IDS)) {
            return Optional.of(DEB);
        }
        if (matchesAnyToken(id, NON_DEB_RPM_DISTRO_IDS) || matchesAnyToken(idLike, NON_DEB_RPM_DISTRO_IDS)) {
            return Optional.of(GENERIC);
        }

        return Optional.empty();
    }

    private static LinuxPackagePreference detectFromPackageManagers() {
        boolean hasDebTool = hasExecutable("dpkg") || hasExecutable("apt-get");
        boolean hasRpmTool = hasExecutable("dnf") || hasExecutable("zypper")
                || hasExecutable("yum") || hasExecutable("rpm");

        if (hasRpmTool && !hasDebTool) {
            return RPM;
        }
        if (hasDebTool && !hasRpmTool) {
            return DEB;
        }
        return GENERIC;
    }

    private static boolean hasExecutable(String command) {
        List<String> searchDirs = new ArrayList<>();
        String pathEnv = System.getenv("PATH");
        if (pathEnv != null && !pathEnv.isBlank()) {
            for (String entry : pathEnv.split(File.pathSeparator)) {
                if (!entry.isBlank()) {
                    searchDirs.add(entry);
                }
            }
        }
        searchDirs.add("/usr/bin");
        searchDirs.add("/bin");

        for (String dir : searchDirs) {
            Path candidate = Path.of(dir, command);
            if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) {
                return true;
            }
        }
        return false;
    }

    private static String unquoteOsReleaseValue(String value) {
        if (value.length() >= 2) {
            char first = value.charAt(0);
            char last = value.charAt(value.length() - 1);
            if ((first == '"' && last == '"') || (first == '\'' && last == '\'')) {
                return value.substring(1, value.length() - 1);
            }
        }
        return value;
    }

    private static boolean matchesAnyToken(String value, Set<String> knownIds) {
        if (value == null || value.isBlank()) {
            return false;
        }
        for (String token : value.split("\\s+")) {
            if (knownIds.contains(token)) {
                return true;
            }
        }
        return false;
    }
}
