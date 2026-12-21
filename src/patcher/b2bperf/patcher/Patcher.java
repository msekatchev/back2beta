package b2bperf.patcher;

import java.io.*;
import java.util.*;
import java.util.jar.*;
import java.util.zip.*;
import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;

/**
 * Usage: Patcher <merged.jar> <patch-classes-dir> <out-perf.jar> <runtime-classes-dir> [onlyPatchNames,comma]
 * Reads every class of merged.jar, runs all Patch implementations found in patch-classes-dir,
 * writes changed classes + every runtime class into out-perf.jar (a Prism jar mod layered after Back2Beta).
 */
public final class Patcher {
    static final Map<String, byte[]> ALL = new HashMap<>();
    static final Map<String, ClassNode> HIER = new HashMap<>();

    public static void main(String[] a) throws Exception {
        File merged = new File(a[0]), patchDir = new File(a[1]), out = new File(a[2]), rtDir = new File(a[3]);
        Set<String> only = a.length > 4 && !a[4].isEmpty() ? new HashSet<>(Arrays.asList(a[4].split(","))) : null;
        try (ZipFile z = new ZipFile(merged)) {
            for (Enumeration<? extends ZipEntry> e = z.entries(); e.hasMoreElements();) {
                ZipEntry en = e.nextElement();
                if (en.getName().endsWith(".class")) ALL.put(en.getName().substring(0, en.getName().length() - 6), readAll(z.getInputStream(en)));
            }
        }
        // discover patches
        List<Patch> patches = new ArrayList<>();
        java.net.URLClassLoader cl = new java.net.URLClassLoader(new java.net.URL[]{patchDir.toURI().toURL()}, Patcher.class.getClassLoader());
        List<File> files = new ArrayList<>();
        collect(patchDir, files);
        for (File f : files) {
            String rel = patchDir.toURI().relativize(f.toURI()).getPath();
            if (!rel.endsWith(".class") || rel.contains("$")) continue;
            Class<?> c = cl.loadClass(rel.substring(0, rel.length() - 6).replace('/', '.'));
            if (Patch.class.isAssignableFrom(c) && !c.isInterface() && !java.lang.reflect.Modifier.isAbstract(c.getModifiers())) {
                Patch p = (Patch) c.getConstructor().newInstance();
                if (only == null || only.contains(p.name())) patches.add(p);
            }
        }
        patches.sort(Comparator.comparing(Patch::name));
        System.out.println("[Patcher] patches: " + patches.stream().map(Patch::name).reduce((x, y) -> x + ", " + y).orElse("(none)"));
        Map<String, byte[]> changed = new TreeMap<>();
        List<String> names = new ArrayList<>(ALL.keySet());
        Collections.sort(names);
        for (String n : names) {
            ClassNode cn = new ClassNode();
            new ClassReader(ALL.get(n)).accept(cn, 0);
            boolean mod = false;
            for (Patch p : patches) {
                if (p.transform(n, cn)) {
                    mod = true;
                    System.out.println("[Patcher]   " + p.name() + " -> " + n);
                }
            }
            if (mod) changed.put(n, write(cn));
        }
        for (Patch p : patches) p.verifyComplete();
        try (JarOutputStream jo = new JarOutputStream(new FileOutputStream(out))) {
            for (Map.Entry<String, byte[]> e : changed.entrySet()) put(jo, e.getKey() + ".class", e.getValue());
            List<File> rt = new ArrayList<>();
            collect(rtDir, rt);
            for (File f : rt) {
                String rel = rtDir.toURI().relativize(f.toURI()).getPath();
                if (ALL.containsKey(rel.replaceAll("\\.class$", ""))) throw new IllegalStateException("runtime class collides with game class: " + rel);
                try (InputStream in = new FileInputStream(f)) { put(jo, rel, readAll(in)); }
            }
        }
        System.out.println("[Patcher] wrote " + changed.size() + " patched classes to " + out);
    }

    static byte[] write(ClassNode cn) {
        boolean frames = (cn.version & 0xFFFF) >= Opcodes.V1_7;
        ClassWriter cw = new ClassWriter(frames ? ClassWriter.COMPUTE_FRAMES : ClassWriter.COMPUTE_MAXS) {
            @Override
            protected String getCommonSuperClass(String t1, String t2) {
                if (t1.equals(t2)) return t1;
                List<String> s1 = supers(t1);
                for (String s : supers(t2)) if (s1.contains(s) && !isInterface(s)) return s;
                return "java/lang/Object";
            }
        };
        cn.accept(cw);
        byte[] b = cw.toByteArray();
        new ClassReader(b).accept(new org.objectweb.asm.util.CheckClassAdapter(new ClassWriter(0), false), 0);
        return b;
    }

    static boolean isInterface(String n) {
        ClassNode c = node(n);
        return c != null && (c.access & Opcodes.ACC_INTERFACE) != 0;
    }

    static List<String> supers(String n) {
        List<String> r = new ArrayList<>();
        while (n != null) {
            r.add(n);
            ClassNode c = node(n);
            n = c == null ? (n.equals("java/lang/Object") ? null : "java/lang/Object") : c.superName;
        }
        return r;
    }

    static ClassNode node(String n) {
        return HIER.computeIfAbsent(n, k -> {
            try {
                byte[] b = ALL.get(k);
                if (b == null) {
                    InputStream in = ClassLoader.getSystemResourceAsStream(k + ".class");
                    if (in == null) return null;
                    b = readAll(in);
                }
                ClassNode c = new ClassNode();
                new ClassReader(b).accept(c, ClassReader.SKIP_CODE);
                return c;
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
    }

    static void collect(File d, List<File> out) {
        File[] fs = d.listFiles();
        if (fs == null) return;
        Arrays.sort(fs);
        for (File f : fs) if (f.isDirectory()) collect(f, out); else out.add(f);
    }

    static void put(JarOutputStream jo, String name, byte[] b) throws IOException {
        JarEntry je = new JarEntry(name);
        je.setTime(0L);
        jo.putNextEntry(je);
        jo.write(b);
        jo.closeEntry();
    }

    static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[65536];
        for (int r; (r = in.read(buf)) > 0;) bo.write(buf, 0, r);
        return bo.toByteArray();
    }
}
