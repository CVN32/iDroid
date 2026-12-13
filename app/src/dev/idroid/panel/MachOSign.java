// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Ad hoc code signatures for an IPA's app as it is installed (Installer, before the installer
 * daemon in iOS takes it), as a sideloading tool signs an app for a phone, and a report of every
 * executable file in it for the logs.
 *
 * ikernel checks no signature (kernel/codesign.cpp reads a signature's identifier, team and
 * entitlements; csops says every program is valid), but two things still depend on one:
 * <ul>
 * <li>dyld refuses to load a library that has no LC_CODE_SIGNATURE at all (an app then quits as
 * it opens). Libraries put into an app after it was built (a tweak's dylib) often have none:
 * the tool that installs such an app on a phone signs them.</li>
 * <li>iOS's daemons take an app's entitlements from its signature. An app with none (unsigned,
 * or signed without them) has no application-identifier or keychain group, and the keychain
 * refuses it.</li>
 * </ul>
 * So a Mach-O with no signature gets an ad hoc one, and the executable of each app or extension
 * whose entitlements lack an application-identifier gets one with its entitlements and these
 * added (application-identifier, team-identifier, keychain-access-groups). A Mach-O already
 * signed, with them, is left as it is. An ad hoc signature: a CodeDirectory (SHA-256 of every
 * 4 KiB page up to the signature), the empty requirements, the entitlements as XML and DER, and
 * an empty CMS blob, as `codesign -s -` writes. The file's layout follows: LC_CODE_SIGNATURE
 * added where there was none (in the room after the load commands), __LINKEDIT grown to hold
 * the signature, fat files' slices moved. Plain Java, so it runs on a computer too.
 */
final class MachOSign {
    /** The team of entitlements added to an app whose signature names none. */
    static final String TEAM = "IDROIDTEAM";

    interface Report {
        void line(String s);
    }

    private static final int PAGE = 4096;
    private static final int LC_SEGMENT_64 = 0x19, LC_CODE_SIGNATURE = 0x1d, LC_ENCRYPTION_INFO_64 = 0x2c,
            LC_RPATH = 0x8000001c, LC_LOAD_DYLIB = 0xc, LC_LOAD_WEAK_DYLIB = 0x80000018,
            LC_REEXPORT_DYLIB = 0x8000001f, LC_LAZY_LOAD_DYLIB = 0x20, LC_LOAD_UPWARD_DYLIB = 0x80000023;
    private static final int CPU_ARM64 = 0x0100000c, MH_EXECUTE = 2;

    private MachOSign() { }

    /** A bundle's facts for its executable: the identifier and whether it is an app's (entitled). */
    private static final class Bundle {
        File dir, exe, info;
        String id;
        boolean entitled;  // an app, app extension or XPC service: a process of its own
    }

    /**
     * Signs what the app at `app` (Payload/NAME.app, unpacked) needs, and reports every Mach-O
     * file in it. `iosRoot`, the iOS root file system (or null), is where libraries an app names
     * by absolute path outside the system's own are looked for.
     */
    static void app(File app, File iosRoot, Report r) throws IOException {
        List<Bundle> bundles = new ArrayList<>();
        Map<String, Bundle> byExe = new LinkedHashMap<>();
        ArrayDeque<File> dirs = new ArrayDeque<>();
        List<File> files = new ArrayList<>();
        dirs.add(app);
        while (!dirs.isEmpty()) {
            File d = dirs.poll();
            Bundle b = bundle(d, r);
            if (b != null) {
                bundles.add(b);
                if (b.exe != null) byExe.put(b.exe.getPath(), b);
            }
            File[] list = d.listFiles();
            if (list == null) continue;
            java.util.Arrays.sort(list);
            for (File f : list) {
                if (Files.isSymbolicLink(f.toPath())) continue;
                if (f.isDirectory()) dirs.add(f);
                else if (f.isFile()) files.add(f);
            }
        }
        Bundle main = bundles.isEmpty() ? null : bundles.get(0);
        if (main == null || main.exe == null) {
            r.line("no Info.plist with CFBundleExecutable in " + app.getName() + ": nothing signed");
            return;
        }
        // The app's own executable first, then the others: the report reads from the top.
        files.remove(main.exe);
        files.add(0, main.exe);
        int signed = 0, macho = 0;
        for (File f : files) {
            if (!isMachO(f)) continue;
            macho++;
            Bundle b = byExe.get(f.getPath());
            String rel = app.toPath().relativize(f.toPath()).toString();
            if (sign(f, rel, b, main, iosRoot, r)) signed++;
        }
        r.line(macho + " executable files, " + signed + " signed now");
    }

    /** The bundle at `d` (NAME.app, .appex, .framework, .xpc with an Info.plist), or null. */
    private static Bundle bundle(File d, Report r) {
        String n = d.getName();
        boolean entitled = n.endsWith(".app") || n.endsWith(".appex") || n.endsWith(".xpc");
        if (!entitled && !n.endsWith(".framework")) return null;
        File info = new File(d, "Info.plist");
        if (!info.isFile()) return null;
        Bundle b = new Bundle();
        b.dir = d;
        b.info = info;
        b.entitled = entitled;
        try {
            Object p = Plist.parse(Files.readAllBytes(info.toPath()));
            b.id = Plist.string(p, "CFBundleIdentifier");
            String exe = Plist.string(p, "CFBundleExecutable");
            if (exe != null && !exe.contains("/")) b.exe = new File(d, exe);
            if (n.endsWith(".app") && p instanceof Map) {
                Map<?, ?> m = (Map<?, ?>) p;
                r.line(n + ": " + b.id + ", executable " + exe + ", version " + m.get("CFBundleShortVersionString")
                        + ", needs iOS " + m.get("MinimumOSVersion")
                        + (m.get("UIRequiredDeviceCapabilities") != null ? ", needs " + m.get("UIRequiredDeviceCapabilities") : "")
                        + (new File(d, "SC_Info").isDirectory() ? ", has App Store DRM files (SC_Info)" : "")
                        + (new File(d, "embedded.mobileprovision").isFile() ? ", has a provisioning profile" : ""));
            }
        } catch (IOException | RuntimeException e) {
            r.line(n + ": Info.plist unreadable (" + e.getMessage() + ")");
        }
        return b;
    }

    static boolean isMachO(File f) {
        if (f.length() < 32) return false;
        try (RandomAccessFile in = new RandomAccessFile(f, "r")) {
            int m = in.readInt();
            return m == 0xcffaedfe || m == 0xcefaedfe || m == 0xcafebabe || m == 0xcafebabf;
        } catch (IOException e) {
            return false;
        }
    }

    /** One architecture's Mach-O in a file, and what signing it changes. */
    private static final class Slice {
        long off, size;
        int align, cpu, cpusub;
        boolean is64;
        // From the load commands.
        byte[] head;  // mach header + load commands
        int filetype, ncmds, sizeofcmds;
        long textOff, textSize, firstSect = Long.MAX_VALUE, segEnd;
        int linkedit = -1, sigCmd = -1;
        long sigOff, sigSize;
        int cryptid;
        List<String> deps = new ArrayList<>();
        List<String> rpaths = new ArrayList<>();
        // From an existing signature.
        boolean hasSig, sigReadable;
        String ident, team;
        byte[] entsXml, entsDer;
        // The new signature.
        boolean sign;
        String why;
        byte[] newHead, sig;
        long dataoff, datasize;
        Map<String, Object> ents;
        String newIdent, newTeam;
        File bundleInfo, bundleResources;  // for a bundle's executable: hashed into the signature
    }

    /** Signs one file when it needs it. True when it did. */
    private static boolean sign(File f, String rel, Bundle b, Bundle main, File iosRoot, Report r) throws IOException {
        List<Slice> slices = new ArrayList<>();
        boolean fat;
        try (RandomAccessFile in = new RandomAccessFile(f, "r")) {
            int magic = in.readInt();
            fat = magic == 0xcafebabe || magic == 0xcafebabf;
            if (fat) {
                boolean fat64 = magic == 0xcafebabf;
                int n = in.readInt();
                if (n <= 0 || n > 16) { r.line(rel + ": bad fat header, left as is"); return false; }
                for (int i = 0; i < n; i++) {
                    Slice s = new Slice();
                    s.cpu = in.readInt();
                    s.cpusub = in.readInt();
                    s.off = fat64 ? in.readLong() : in.readInt() & 0xffffffffL;
                    s.size = fat64 ? in.readLong() : in.readInt() & 0xffffffffL;
                    s.align = in.readInt();
                    if (fat64) in.readInt();
                    slices.add(s);
                }
            } else {
                Slice s = new Slice();
                s.off = 0;
                s.size = f.length();
                slices.add(s);
            }
            for (Slice s : slices) {
                if (s.off + s.size > f.length()) { r.line(rel + ": cut short, left as is"); return false; }
                read(in, s);
            }
        }
        boolean entitled = b != null && b.entitled;
        String what = rel + (b == main ? " (the app's executable)" : entitled ? " (" + b.id + ")" : "");
        boolean first = true, any = false;
        StringBuilder arches = new StringBuilder();
        for (Slice s : slices) {
            if (arches.length() > 0) arches.append('+');
            arches.append(arch(s.cpu));
            if (!s.is64 || s.cpu != CPU_ARM64) continue;
            plan(s, f, b, entitled);
            if (first) {
                r.line(what + ": " + describe(s));
                deps(s, f, main, iosRoot, r, rel);
                first = false;
            }
            any |= s.sign;
        }
        if (first) {
            r.line(what + ": " + arches + ", no 64-bit ARM code (iOS cannot run it)");
            return false;
        }
        if (!any) return false;
        // Every slice that needs it, into a new file that then takes the old one's place.
        for (Slice s : slices) if (s.sign) prepare(s, f, b);
        File tmp = new File(f.getPath() + ".idroid-sign");
        try (RandomAccessFile in = new RandomAccessFile(f, "r");
             OutputStream out = new BufferedOutputStream(new FileOutputStream(tmp), 1 << 16)) {
            if (fat) {
                long at = 8 + 20L * slices.size();
                ByteBuffer h = ByteBuffer.allocate((int) at).order(ByteOrder.BIG_ENDIAN);
                h.putInt(0xcafebabe).putInt(slices.size());
                long[] offs = new long[slices.size()];
                for (int i = 0; i < slices.size(); i++) {
                    Slice s = slices.get(i);
                    long a = 1L << Math.min(s.align, 20);
                    at = (at + a - 1) / a * a;
                    offs[i] = at;
                    long size = s.sign ? s.dataoff + s.datasize : s.size;
                    if (at + size > 0xffffffffL) throw new IOException("too big for a fat file");
                    h.putInt(s.cpu).putInt(s.cpusub).putInt((int) at).putInt((int) size).putInt(s.align);
                    at += size;
                }
                out.write(h.array());
                long pos = h.capacity();
                for (int i = 0; i < slices.size(); i++) {
                    for (; pos < offs[i]; pos++) out.write(0);
                    Slice s = slices.get(i);
                    pos += write(in, out, s);
                }
            } else {
                write(in, out, slices.get(0));
            }
        } catch (IOException | RuntimeException e) {
            tmp.delete();
            throw e;
        }
        if (!tmp.renameTo(f)) {
            tmp.delete();
            throw new IOException("cannot replace " + f);
        }
        for (Slice s : slices) if (s.sign) { r.line("  -> " + s.why); break; }
        return true;
    }

    private static String arch(int cpu) {
        switch (cpu) {
            case CPU_ARM64: return "arm64";
            case 12: return "armv7";
            case 0x01000007: return "x86_64";
            default: return String.format("cpu %#x", cpu);
        }
    }

    private static String describe(Slice s) {
        StringBuilder d = new StringBuilder(s.filetype == MH_EXECUTE ? "program" : s.filetype == 6 ? "library" : s.filetype == 8 ? "bundle" : "type " + s.filetype);
        if (s.cryptid != 0) d.append(", ENCRYPTED by the App Store (cryptid ").append(s.cryptid).append(")");
        if (!s.hasSig) d.append(", no code signature");
        else if (!s.sigReadable) d.append(", a code signature that cannot be read");
        else {
            d.append(", signed as ").append(s.ident);
            d.append(s.team != null && !s.team.isEmpty() ? " by team " + s.team : " ad hoc");
            if (s.entsXml != null) {
                try {
                    Object p = Plist.parse(s.entsXml);
                    if (p instanceof Map) d.append(", entitlements ").append(((Map<?, ?>) p).keySet());
                } catch (RuntimeException e) {
                    d.append(", entitlements unreadable");
                }
            } else if (s.entsDer != null) {
                d.append(", entitlements (DER only)");
            } else {
                d.append(", no entitlements");
            }
        }
        return d.toString();
    }

    /** The slice's header, load commands and signature. */
    private static void read(RandomAccessFile in, Slice s) throws IOException {
        byte[] h = new byte[32];
        in.seek(s.off);
        in.readFully(h);
        ByteBuffer hb = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN);
        int magic = hb.getInt(0);
        s.is64 = magic == 0xfeedfacf;
        if (!s.is64) return;
        s.cpu = hb.getInt(4);
        s.filetype = hb.getInt(12);
        s.ncmds = hb.getInt(16);
        s.sizeofcmds = hb.getInt(20);
        if (s.sizeofcmds < 0 || 32L + s.sizeofcmds > s.size || s.sizeofcmds > (8 << 20)) { s.is64 = false; return; }
        s.head = new byte[32 + s.sizeofcmds];
        in.seek(s.off);
        in.readFully(s.head);
        ByteBuffer c = ByteBuffer.wrap(s.head).order(ByteOrder.LITTLE_ENDIAN);
        int at = 32;
        for (int i = 0; i < s.ncmds && at + 8 <= s.head.length; i++) {
            int cmd = c.getInt(at), size = c.getInt(at + 4);
            if (size < 8 || at + size > s.head.length) break;
            switch (cmd) {
                case LC_SEGMENT_64: {
                    String name = cstr(s.head, at + 8, 16);
                    long fileoff = c.getLong(at + 40), filesize = c.getLong(at + 48);
                    s.segEnd = Math.max(s.segEnd, fileoff + filesize);
                    if (name.equals("__TEXT")) { s.textOff = fileoff; s.textSize = filesize; }
                    if (name.equals("__LINKEDIT")) s.linkedit = at;
                    int nsects = c.getInt(at + 64);
                    for (int k = 0; k < nsects && at + 72 + (k + 1) * 80 <= at + size; k++) {
                        int sect = at + 72 + k * 80;
                        int type = c.getInt(sect + 64) & 0xff;
                        long offset = c.getInt(sect + 48) & 0xffffffffL;
                        if (offset != 0 && type != 0x1 && type != 0xc && type != 0x12 && c.getLong(sect + 40) != 0)
                            s.firstSect = Math.min(s.firstSect, offset);
                    }
                    break;
                }
                case LC_CODE_SIGNATURE:
                    s.sigCmd = at;
                    s.sigOff = c.getInt(at + 8) & 0xffffffffL;
                    s.sigSize = c.getInt(at + 12) & 0xffffffffL;
                    break;
                case LC_ENCRYPTION_INFO_64:
                    s.cryptid = c.getInt(at + 16);
                    break;
                case LC_RPATH:
                    s.rpaths.add(cstr(s.head, at + c.getInt(at + 8), size - c.getInt(at + 8)));
                    break;
                case LC_LOAD_DYLIB: case LC_LOAD_WEAK_DYLIB: case LC_REEXPORT_DYLIB: case LC_LAZY_LOAD_DYLIB:
                case LC_LOAD_UPWARD_DYLIB: {
                    int nameoff = c.getInt(at + 8);
                    if (nameoff > 0 && nameoff < size)
                        s.deps.add((cmd == LC_LOAD_WEAK_DYLIB ? "?" : "") + cstr(s.head, at + nameoff, size - nameoff));
                    break;
                }
                default:
                    break;
            }
            at += size;
        }
        if (s.sigCmd < 0) return;
        s.hasSig = true;
        if (s.sigSize < 12 || s.sigSize > (4 << 20) || s.sigOff + s.sigSize > s.size) return;
        byte[] sig = new byte[(int) s.sigSize];
        in.seek(s.off + s.sigOff);
        in.readFully(sig);
        ByteBuffer g = ByteBuffer.wrap(sig).order(ByteOrder.BIG_ENDIAN);
        if (g.getInt(0) != 0xfade0cc0) return;
        int count = g.getInt(8);
        for (int k = 0; k < count && 12 + k * 8 + 8 <= sig.length; k++) {
            int type = g.getInt(12 + k * 8), boff = g.getInt(16 + k * 8);
            if (boff < 0 || boff + 8 > sig.length) continue;
            int bmagic = g.getInt(boff), blen = g.getInt(boff + 4);
            if (blen < 8 || boff + (long) blen > sig.length) continue;
            if (type == 0 && bmagic == 0xfade0c02 && blen >= 52) {
                int version = g.getInt(boff + 8), ioff = g.getInt(boff + 20);
                if (ioff > 0 && ioff < blen) s.ident = cstr(sig, boff + ioff, blen - ioff);
                if (version >= 0x20200) {
                    int toff = g.getInt(boff + 48);
                    if (toff > 0 && toff < blen) s.team = cstr(sig, boff + toff, blen - toff);
                }
                s.sigReadable = true;
            } else if (bmagic == 0xfade7171) {
                s.entsXml = java.util.Arrays.copyOfRange(sig, boff + 8, boff + blen);
            } else if (bmagic == 0xfade7172) {
                s.entsDer = java.util.Arrays.copyOfRange(sig, boff + 8, boff + blen);
            }
        }
    }

    private static String cstr(byte[] b, int at, int max) {
        if (at < 0 || at >= b.length) return "";
        int end = at;
        while (end < b.length && end - at < max && b[end] != 0) end++;
        return new String(b, at, end - at, StandardCharsets.UTF_8);
    }

    /** Whether the slice needs a signature, and why. */
    @SuppressWarnings("unchecked")
    private static void plan(Slice s, File f, Bundle b, boolean entitled) {
        if (!s.hasSig) {
            s.sign = true;
            s.why = "signed ad hoc (it had no signature, which dyld refuses)";
        }
        if (!entitled || b.id == null) return;
        Map<String, Object> ents = new LinkedHashMap<>();
        if (s.entsXml != null) {
            try {
                Object p = Plist.parse(s.entsXml);
                if (p instanceof Map) ents = (Map<String, Object>) p;
            } catch (RuntimeException e) {
                if (!s.sign) return;  // entitlements this cannot read: left as they are
            }
        } else if (s.entsDer != null && !s.sign) {
            return;  // only the DER form, which this does not read: left as it is
        }
        if (ents.get("application-identifier") instanceof String) {
            if (s.sign) s.ents = ents;  // signed now anyway: its entitlements stay
            return;
        }
        String team = s.team != null && !s.team.isEmpty() ? s.team : null;
        Object group = ents.get("com.apple.developer.team-identifier");
        if (team == null && group instanceof String) team = (String) group;
        if (team == null) team = TEAM;
        String appId = team + "." + b.id;
        ents.put("application-identifier", appId);
        if (!(ents.get("com.apple.developer.team-identifier") instanceof String)) ents.put("com.apple.developer.team-identifier", team);
        if (!(ents.get("keychain-access-groups") instanceof List)) {
            List<Object> groups = new ArrayList<>();
            groups.add(appId);
            ents.put("keychain-access-groups", groups);
        }
        s.ents = ents;
        s.newTeam = team;
        s.sign = true;
        s.why = (s.hasSig ? "signed again ad hoc" : "signed ad hoc") + " with application-identifier " + appId
                + " and keychain group (" + (s.hasSig ? "its entitlements had none" : "it had no signature") + ")";
    }

    /** Lists the libraries the slice loads from outside the system, and those not there. */
    private static void deps(Slice s, File f, Bundle main, File iosRoot, Report r, String rel) {
        File exeDir = main.exe.getParentFile(), loaderDir = f.getParentFile();
        Set<String> rpaths = new LinkedHashSet<>(s.rpaths);
        rpaths.add("@executable_path/Frameworks");
        for (String dep : s.deps) {
            boolean weak = dep.startsWith("?");
            String path = weak ? dep.substring(1) : dep;
            if (path.startsWith("/System/") || path.startsWith("/usr/lib/")) continue;  // in the shared cache
            File found = null;
            if (path.startsWith("@rpath/")) {
                for (String rp : rpaths) {
                    File c = resolve(rp + path.substring(6), exeDir, loaderDir, iosRoot);
                    if (c != null && c.exists()) { found = c; break; }
                }
            } else {
                File c = resolve(path, exeDir, loaderDir, iosRoot);
                if (c != null && c.exists()) found = c;
            }
            r.line("  loads " + path + (weak ? " (weak)" : "") + (found != null ? "" : iosRoot == null && path.startsWith("/")
                    ? " (not checked)" : weak ? ": not there, skipped" : ": NOT THERE, dyld stops the app"));
        }
    }

    private static File resolve(String p, File exeDir, File loaderDir, File iosRoot) {
        if (p.startsWith("@executable_path/")) return new File(exeDir, p.substring(17));
        if (p.startsWith("@loader_path/")) return new File(loaderDir, p.substring(13));
        if (p.startsWith("/") && iosRoot != null) return new File(iosRoot, p.substring(1));
        return null;
    }

    /** The new load commands and the signature's size (everything but the page hashes). */
    private static void prepare(Slice s, File f, Bundle b) throws IOException {
        ByteBuffer c = ByteBuffer.wrap(s.head).order(ByteOrder.LITTLE_ENDIAN);
        if (s.linkedit < 0) throw new IOException(f.getName() + ": no __LINKEDIT segment");
        long leOff = c.getLong(s.linkedit + 40), leSize = c.getLong(s.linkedit + 48);
        int sigCmd = s.sigCmd;
        byte[] head = s.head;
        if (sigCmd >= 0) {
            s.dataoff = s.sigOff;
            if (s.dataoff < leOff || s.dataoff > s.size) throw new IOException(f.getName() + ": signature outside __LINKEDIT");
        } else {
            if (s.firstSect != Long.MAX_VALUE && 32L + s.sizeofcmds + 16 > s.firstSect)
                throw new IOException(f.getName() + ": no room for a signature's load command");
            if (leOff + leSize < s.segEnd) throw new IOException(f.getName() + ": __LINKEDIT is not last");
            s.dataoff = (Math.max(leOff + leSize, s.size) + 15) & ~15L;
            head = java.util.Arrays.copyOf(s.head, s.head.length + 16);
            sigCmd = s.head.length;
            ByteBuffer n = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN);
            n.putInt(sigCmd, LC_CODE_SIGNATURE).putInt(sigCmd + 4, 16);
            n.putInt(16, s.ncmds + 1).putInt(20, s.sizeofcmds + 16);
        }
        boolean bundleExe = b != null && b.exe != null && b.exe.equals(f);
        s.newIdent = bundleExe && b.id != null ? b.id : stem(f.getName());
        if (bundleExe) {
            s.bundleInfo = b.info;
            s.bundleResources = new File(b.dir, "_CodeSignature/CodeResources");
        }
        if (s.newTeam == null && s.team != null && !s.team.isEmpty() && s.ents != null) s.newTeam = s.team;
        int nCode = (int) ((s.dataoff + PAGE - 1) / PAGE);
        // The entitlements as they will be, then the signature's size: the CodeDirectory,
        // requirements (empty), entitlements (XML, DER), CMS (empty) and the SuperBlob's index.
        s.entsXml = s.ents != null ? Plist.xml(s.ents).getBytes(StandardCharsets.UTF_8) : null;
        s.entsDer = s.ents != null ? Plist.der(s.ents) : null;
        long total = 12 + 8 * blobCount(s) + cdLength(s, nCode) + 12 + 8 + (s.entsXml != null ? 8 + s.entsXml.length : 0)
                + (s.entsDer != null ? 8 + s.entsDer.length : 0);
        s.datasize = (total + 15) & ~15L;
        ByteBuffer n = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN);
        n.putInt(sigCmd + 8, (int) s.dataoff).putInt(sigCmd + 12, (int) s.datasize);
        long newLeSize = s.dataoff + s.datasize - leOff;
        n.putLong(s.linkedit + 48, newLeSize);
        long vmsize = n.getLong(s.linkedit + 32);
        long need = (newLeSize + 0x3fff) & ~0x3fffL;
        if (need > vmsize) n.putLong(s.linkedit + 32, need);
        s.newHead = head;
    }

    private static int blobCount(Slice s) {
        return 3 + (s.entsXml != null ? 1 : 0) + (s.entsDer != null ? 1 : 0);
    }

    private static int nSpecial(Slice s) {
        return s.ents == null ? 2 : s.entsDer != null ? 7 : 5;
    }

    private static long cdLength(Slice s, int nCode) {
        int ident = s.newIdent.getBytes(StandardCharsets.UTF_8).length + 1;
        int team = s.newTeam != null ? s.newTeam.getBytes(StandardCharsets.UTF_8).length + 1 : 0;
        return 88 + ident + team + 32L * (nSpecial(s) + nCode);
    }

    private static String stem(String name) {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    /** Writes the slice (signed when it is to be) and returns how many bytes. */
    private static long write(RandomAccessFile in, OutputStream out, Slice s) throws IOException {
        byte[] buf = new byte[1 << 16];
        if (!s.sign) {
            in.seek(s.off);
            for (long left = s.size; left > 0; ) {
                int n = in.read(buf, 0, (int) Math.min(buf.length, left));
                if (n < 0) throw new IOException("cut short");
                out.write(buf, 0, n);
                left -= n;
            }
            return s.size;
        }
        MessageDigest sha = sha256();
        int nCode = (int) ((s.dataoff + PAGE - 1) / PAGE);
        byte[] hashes = new byte[32 * nCode];
        // The slice's bytes up to the signature: the new header, then the old bytes (as far as
        // they went before the old signature or the end), then zeros.
        long origEnd = s.sigCmd >= 0 ? s.sigOff : s.size;
        byte[] page = new byte[PAGE];
        long pos = 0;
        int page_i = 0;
        in.seek(s.off);
        while (pos < s.dataoff) {
            int len = (int) Math.min(PAGE, s.dataoff - pos);
            int filled = 0;
            // From the old file where there is one (the header part is overwritten after).
            if (pos < origEnd) {
                int want = (int) Math.min(len, origEnd - pos);
                in.seek(s.off + pos);
                in.readFully(page, 0, want);
                filled = want;
            }
            java.util.Arrays.fill(page, filled, len, (byte) 0);
            if (pos < s.newHead.length) {
                int n = (int) Math.min(len, s.newHead.length - pos);
                System.arraycopy(s.newHead, (int) pos, page, 0, n);
            }
            out.write(page, 0, len);
            sha.update(page, 0, len);
            System.arraycopy(sha.digest(), 0, hashes, 32 * page_i++, 32);
            pos += len;
        }
        byte[] sig = signature(s, hashes, nCode);
        out.write(sig);
        for (long k = sig.length; k < s.datasize; k++) out.write(0);
        return s.dataoff + s.datasize;
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] blob(int magic, byte[] body) {
        ByteBuffer b = ByteBuffer.allocate(8 + body.length).order(ByteOrder.BIG_ENDIAN);
        b.putInt(magic).putInt(8 + body.length).put(body);
        return b.array();
    }

    /** The SuperBlob: CodeDirectory, requirements, entitlements (XML, DER), CMS. */
    private static byte[] signature(Slice s, byte[] hashes, int nCode) throws IOException {
        byte[] req = blob(0xfade0c01, new byte[] {0, 0, 0, 0});  // a requirements set of none
        byte[] xml = s.entsXml != null ? blob(0xfade7171, s.entsXml) : null;
        byte[] der = s.entsDer != null ? blob(0xfade7172, s.entsDer) : null;
        byte[] cms = blob(0xfade0b01, new byte[0]);
        int nSpecial = nSpecial(s);
        byte[][] special = new byte[nSpecial + 1][];
        MessageDigest sha = sha256();
        // -1 Info.plist, -2 requirements, -3 resources (_CodeSignature/CodeResources), -5, -7 entitlements.
        File bundleInfo = s.bundleInfo;
        if (bundleInfo != null && bundleInfo.isFile()) special[1] = sha.digest(Files.readAllBytes(bundleInfo.toPath()));
        special[2] = sha.digest(req);
        if (nSpecial >= 3 && s.bundleResources != null && s.bundleResources.isFile())
            special[3] = sha.digest(Files.readAllBytes(s.bundleResources.toPath()));
        if (xml != null && nSpecial >= 5) special[5] = sha.digest(xml);
        if (der != null && nSpecial >= 7) special[7] = sha.digest(der);

        byte[] ident = (s.newIdent + "\0").getBytes(StandardCharsets.UTF_8);
        byte[] team = s.newTeam != null ? (s.newTeam + "\0").getBytes(StandardCharsets.UTF_8) : new byte[0];
        int hashOffset = 88 + ident.length + team.length + 32 * nSpecial;
        int cdLen = hashOffset + 32 * nCode;
        ByteBuffer cd = ByteBuffer.allocate(cdLen).order(ByteOrder.BIG_ENDIAN);
        cd.putInt(0xfade0c02).putInt(cdLen).putInt(0x20400).putInt(0x2 /* CS_ADHOC */);
        cd.putInt(hashOffset).putInt(88).putInt(nSpecial).putInt(nCode).putInt((int) s.dataoff);
        cd.put((byte) 32).put((byte) 2 /* SHA-256 */).put((byte) 0).put((byte) 12);
        cd.putInt(0);  // spare2
        cd.putInt(0);  // scatterOffset
        cd.putInt(team.length > 0 ? 88 + ident.length : 0);
        cd.putInt(0);  // spare3
        cd.putLong(0);  // codeLimit64
        cd.putLong(s.textOff).putLong(s.textSize).putLong(s.filetype == MH_EXECUTE ? 1 /* CS_EXECSEG_MAIN_BINARY */ : 0);
        cd.put(ident).put(team);
        for (int k = nSpecial; k >= 1; k--) cd.put(special[k] != null ? special[k] : new byte[32]);
        cd.put(hashes);

        List<int[]> index = new ArrayList<>();
        List<byte[]> blobs = new ArrayList<>();
        blobs.add(cd.array()); index.add(new int[] {0});
        blobs.add(req); index.add(new int[] {2});
        if (xml != null) { blobs.add(xml); index.add(new int[] {5}); }
        if (der != null) { blobs.add(der); index.add(new int[] {7}); }
        blobs.add(cms); index.add(new int[] {0x10000});
        int at = 12 + 8 * blobs.size();
        int len = at;
        for (byte[] bl : blobs) len += bl.length;
        ByteArrayOutputStream o = new ByteArrayOutputStream(len);
        ByteBuffer h = ByteBuffer.allocate(at).order(ByteOrder.BIG_ENDIAN);
        h.putInt(0xfade0cc0).putInt(len).putInt(blobs.size());
        for (int i = 0; i < blobs.size(); i++) {
            h.putInt(index.get(i)[0]).putInt(at);
            at += blobs.get(i).length;
        }
        o.write(h.array());
        for (byte[] bl : blobs) o.write(bl);
        if (len > s.datasize) throw new IOException("signature larger than planned");
        return o.toByteArray();
    }
}
