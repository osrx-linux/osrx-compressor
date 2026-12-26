package compressor;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

public class OSRXCompressor {

    private static String workDir = "/var/tmp/live-snapshot-workspace";
    private static String isoOutput = "/tmp/custom-live-system.iso";
    private static String bootName = "Install OS/RX";
    private static String toolVersion = "1.2";

    public static void wrongArgs(String[] args) {
        System.err.println("Incorrect Syntax! usage: sudo java -jar compressor.jar <iso_output> <temp_work_dir> <grub_title>");
        System.err.println("Args given: ");
        for (int i = 0; i < args.length; i++) {
            System.out.println(i + "> " + args[i]);
        }
        System.exit(1);
    }

    public static void main(String[] args) throws IOException {
        if (!"root".equals(System.getProperty("user.name"))) {
            System.err.println("Error: This application must be run as root (sudo).");
            System.exit(1);
        }

        if (args.length != 3) {
            if (args.length > 0 && args[0].contains("--license")) {
                System.out.println(License.license);
                System.exit(0);
            } else if (args.length > 0 && args[0].contains("--help")) {
                System.out.println("OS/RX Compressor " + toolVersion +
                        "\n-----------------------\n" +
                        "Usage: java -jar compressor.jar <iso_output> <temp_work_dir> <grub_title>\n" +
                        "Other parameters:\n" +
                        "--license : Shows the GPLv3 License\n" +
                        "--help    : Shows this");
                System.exit(0);
            } else {
                wrongArgs(args);
            }
        } else {
            isoOutput = Paths.get(args[0]).toAbsolutePath().normalize().toString();
            workDir = Paths.get(args[1]).toAbsolutePath().normalize().toString();
            bootName = args[2];
        }

        System.out.println("OS/RX Compressor " + toolVersion);
        System.out.println("Work Dir  : " + workDir);
        System.out.println("ISO Output: " + isoOutput);
        System.out.println("Boot Title: " + bootName);
        System.out.println("Correct? (Enter to continue, Ctrl+C to stop)");
        new BufferedReader(new InputStreamReader(System.in)).readLine();

        try {
            setupWorkspace();
            stageRootFilesystem();
            configureLiveUserAndCleanup();
            prepareBootFilesAndIso();

            System.out.println("Success! Live ISO created at: " + isoOutput);
        } catch (Exception e) {
            System.err.println("Build failed: " + e.getMessage());
            e.printStackTrace();
            System.exit(1);
        } finally {
            cleanupMounts();
        }
    }

    private static void setupWorkspace() throws Exception {
        System.out.println("Setting up workspace directory...");
        Path workPath = Paths.get(workDir);
        if (Files.exists(workPath)) {
            cleanupMounts();
            runProcess(Arrays.asList("bash", "-c", "rm -rf " + shellQuote(workDir) + "/*"));
        }
        Files.createDirectories(workPath.resolve("rootfs"));
        Files.createDirectories(workPath.resolve("iso/live"));
        Files.createDirectories(workPath.resolve("iso/boot/grub"));
    }

    private static void stageRootFilesystem() throws Exception {
        System.out.println("Setting up root filesystem using rsync (this can take a while)...");

        String normalizedWorkDir = Paths.get(workDir).toAbsolutePath().normalize().toString();

        List<String> command = Arrays.asList(
            "rsync", "-aAXx", "/", workDir + "/rootfs/",
            "--exclude=/proc/*",
            "--exclude=/sys/*",
            "--exclude=/dev/*",
            "--exclude=/run/*",
            "--exclude=/tmp/*",
            "--exclude=/var/tmp/*",
            "--exclude=/mnt/*",
            "--exclude=/media/*",
            "--exclude=/lost+found",
            "--exclude=" + normalizedWorkDir
        );

        runProcess(command);
    }

    private static void configureLiveUserAndCleanup() throws Exception {
        System.out.println("Getting user configurations into /etc/skel, setting up passwordless 'demo' user, and updating initrd...");

        String rootfsDir = workDir + "/rootfs";
        runProcess(Arrays.asList("mount", "--bind", "/dev", rootfsDir + "/dev"));
        runProcess(Arrays.asList("mount", "--bind", "/dev/pts", rootfsDir + "/dev/pts"));
        runProcess(Arrays.asList("mount", "--bind", "/proc", rootfsDir + "/proc"));
        runProcess(Arrays.asList("mount", "--bind", "/sys", rootfsDir + "/sys"));
        runProcess(Arrays.asList("mount", "--bind", "/run", rootfsDir + "/run"));

        String setupScript =
            "#!/bin/bash\n" +
            "set -e\n" +
            "export DEBIAN_FRONTEND=noninteractive\n" +
            "apt-get update && apt-get install -y live-boot live-config\n" +
            "if [ -f /etc/initramfs-tools/initramfs.conf ]; then\n" +
            "    sed -i 's/^MODULES=.*/MODULES=most/' /etc/initramfs-tools/initramfs.conf\n" +
            "fi\n" +
            "ORIG_USER=$(awk -F: '($3 >= 1000 && $1 != \"nobody\" && $1 != \"demo\") {print $1; exit}' /etc/passwd)\n" +
            "if [ -n \"$ORIG_USER\" ] && [ -d \"/home/$ORIG_USER\" ]; then\n" +
            "    echo \"[*] Copying user profiles from /home/$ORIG_USER to /etc/skel...\"\n" +
            "    cp -a /home/$ORIG_USER/. /etc/skel/ 2>/dev/null || true\n" +
            "    rm -rf /etc/skel/.cache \\\n" +
            "           /etc/skel/.local/share/Trash \\\n" +
            "           /etc/skel/.thumbnails \\\n" +
            "           /etc/skel/.local/share/recently-used.rdf \\\n" +
            "           /etc/skel/.local/share/gvfs-metadata \\\n" +
            "           /etc/skel/.bash_history \\\n" +
            "           /etc/skel/.lesshst \\\n" +
            "           /etc/skel/.viminfo \\\n" +
            "           /etc/skel/.ICEauthority \\\n" +
            "           /etc/skel/.Xauthority\n" +
            "fi\n" +
            "for user in $(awk -F: '($3 >= 1000 && $1 != \"nobody\") {print $1}' /etc/passwd); do\n" +
            "    userdel -r \"$user\" 2>/dev/null || true\n" +
            "done\n" +
            "useradd -m -d /home/demo -s /bin/bash -u 1000 demo\n" +
            "passwd -d demo\n" +
            "usermod -aG sudo,adm,cdrom,plugdev,lpadmin demo 2>/dev/null || true\n" +
            "update-initramfs -u -k all\n" +
            "apt-get clean\n" +
            "rm -rf /var/log/* /tmp/* /var/tmp/*\n" +
            "find /var/cache -type f -delete 2>/dev/null || true\n";

        Path scriptPath = Paths.get(rootfsDir, "tmp/setup_live.sh");
        Files.writeString(scriptPath, setupScript);
        scriptPath.toFile().setExecutable(true);

        try {
            runProcess(Arrays.asList("chroot", rootfsDir, "/tmp/setup_live.sh"));
        } finally {
            Files.deleteIfExists(scriptPath);
            cleanupMounts();
        }
    }

    private static void cleanupMounts() {
        String rootfsDir = workDir + "/rootfs";
        List<String> subs = Arrays.asList("run", "sys", "proc", "dev/pts", "dev");
        for (String sub : subs) {
            try {
                executeCommand("mountpoint -q " + shellQuote(rootfsDir + "/" + sub)
                        + " && umount -lf " + shellQuote(rootfsDir + "/" + sub) + " || true");
            } catch (Exception ignored) {
            }
        }
    }

    private static void prepareBootFilesAndIso() throws Exception {
        System.out.println("Locating matching kernel and live-enabled initrd from staged environment...");

        Path bootPath = Paths.get(workDir, "rootfs/boot");
        File bootDir = bootPath.toFile();
        File[] kernelFiles = bootDir.listFiles((dir, name) -> name.startsWith("vmlinuz-"));

        if (kernelFiles == null || kernelFiles.length == 0) {
            throw new IllegalStateException("No vmlinuz-* kernel found in staged /boot directory.");
        }

        Arrays.sort(kernelFiles, Comparator.comparing(File::getName).reversed());
        File selectedKernel = kernelFiles[0];
        String version = selectedKernel.getName().substring("vmlinuz-".length());

        Optional<Path> matchedInitrd = Files.list(bootPath)
            .filter(p -> {
                String name = p.getFileName().toString();
                return name.equals("initrd.img-" + version) || name.startsWith("initramfs-" + version);
            })
            .findFirst();

        if (matchedInitrd.isEmpty()) {
            throw new IllegalStateException("Matching initrd/initramfs not found for kernel version: " + version);
        }

        System.out.println("Selected kernel: " + selectedKernel.getName());
        System.out.println("Selected initrd: " + matchedInitrd.get().getFileName());

        Files.copy(selectedKernel.toPath(), Paths.get(workDir, "iso/live/vmlinuz"), StandardCopyOption.REPLACE_EXISTING);
        Files.copy(matchedInitrd.get(), Paths.get(workDir, "iso/live/initrd"), StandardCopyOption.REPLACE_EXISTING);

        System.out.println("Creating compressed SquashFS from staged filesystem (keeping /boot for target installs)...");
        String relWorkDir = workDir.startsWith("/") ? workDir.substring(1) : workDir;
        List<String> mksquashCommand = new ArrayList<>(Arrays.asList(
            "mksquashfs", workDir + "/rootfs", workDir + "/iso/live/filesystem.squashfs",
            "-comp", "zstd",
            "-wildcards",
            "-e",
            "proc/*",
            "sys/*",
            "dev/*",
            "run/*",
            "tmp/*",
            "var/tmp/*",
            relWorkDir
        ));
        runProcess(mksquashCommand);

        String grubCfg = "set timeout=5\n" +
                         "set default=0\n\n" +
                         "menuentry \"" + bootName.replace("\"", "\\\"") + "\" {\n" +
                         "    linux /live/vmlinuz boot=live\n" +
                         "    initrd /live/initrd\n" +
                         "}\n";

        Files.writeString(Paths.get(workDir, "iso/boot/grub/grub.cfg"), grubCfg);

        Path isoParent = Paths.get(isoOutput).getParent();
        if (isoParent != null) {
            Files.createDirectories(isoParent);
        }

        System.out.println("Generating bootable ISO image...");
        List<String> isoCommand = Arrays.asList(
            "grub-mkrescue",
            "-o", isoOutput,
            workDir + "/iso",
            "--joliet"
        );
        runProcess(isoCommand);
    }

    private static String shellQuote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }

    private static void runProcess(List<String> command) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.redirectErrorStream(true);
        Process process = pb.start();

        try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
            String line;
            while ((line = reader.readLine()) != null) {
                System.out.println("    > " + line);
            }
        }

        int exitCode = process.waitFor();
        if (exitCode != 0) {
            throw new RuntimeException("Command exited with non-zero code " + exitCode + ": " + String.join(" ", command));
        }
    }

    private static void executeCommand(String command) throws Exception {
        runProcess(Arrays.asList("bash", "-c", command));
    }
}