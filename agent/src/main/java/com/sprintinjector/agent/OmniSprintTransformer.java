package com.sprintinjector.agent;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.instrument.ClassFileTransformer;
import java.lang.reflect.Field;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.objectweb.asm.util.Textifier;
import org.objectweb.asm.util.TraceMethodVisitor;

/**
 * Omni-sprint transformer.
 *
 * Lunar Client already exposes sprint-toggle for straight-line forward sprint.
 * This patch adds DIAGONAL sprint specifically — sprint engages only when
 * the player is holding a forward/back key AND a strafe key simultaneously
 * (W+A, W+D, S+A, S+D). Pure forward/back/strafe is intentionally NOT
 * affected; Lunar's own sprint toggle handles those cases.
 *
 * Discovery: no MCP mappings vendored. Structural pattern match — any method
 * containing {@code LDC 0.8f + FCMPL/G + IFLT/IFGE} preceded by
 * {@code ALOAD 0 + GETFIELD + GETFIELD} (the {@code this.movementInput.moveForward}
 * chain) is treated as the sprint gate. The owner class of the second
 * GETFIELD is MovementInput; vanilla MovementInput has exactly two float
 * fields (moveForward + moveStrafe), so the OTHER float field on that class
 * is moveStrafe — found via reflection.
 *
 * Patch: replace {@code LDC 0.8f + FCMPL/G + IFLT/IFGE skip_sprint} with:
 * <pre>
 *   FCONST_0
 *   FCMPL
 *   IFEQ skip_sprint     // forward == 0, no diagonal, skip
 *   ALOAD 0
 *   GETFIELD movementInput
 *   GETFIELD moveStrafe
 *   FCONST_0
 *   FCMPL
 *   IFEQ skip_sprint     // strafe == 0, no diagonal, skip
 *                        // both non-zero — fall through to canStartSprinting etc.
 * </pre>
 *
 * Net effect: sprint engages only on diagonal input (W+A / W+D / S+A / S+D).
 */
public final class OmniSprintTransformer implements ClassFileTransformer {

    private final List<String> patchedClasses = new ArrayList<>();
    private final List<String> patchAttempts  = new ArrayList<>();

    // Diagnostic: count of methods containing LDC 0.8f anywhere, plus the
    // first N samples with surrounding instruction context. Helps us see
    // what Lunar's bytecode actually looks like when our strict pattern
    // doesn't match.
    private final AtomicInteger ldc08Count = new AtomicInteger();
    private final List<String> ldc08Samples = Collections.synchronizedList(new ArrayList<>());
    private static final int MAX_SAMPLES = 20;

    @Override
    public byte[] transform(
        ClassLoader loader,
        String className,
        Class<?> classBeingRedefined,
        ProtectionDomain pd,
        byte[] classfileBuffer
    ) {
        if (classfileBuffer == null || className == null) return null;
        if (className.contains("$$")) return null;        // synthetic LambdaForm
        if (className.startsWith("org/objectweb/asm/")) return null;
        if (className.startsWith("com/sprintinjector/")) return null;

        try {
            ClassReader cr = new ClassReader(classfileBuffer);
            ClassNode cn = new ClassNode();
            cr.accept(cn, 0);

            // Diagnostic pass: count LDC 0.8f occurrences anywhere in the class
            // and capture the first MAX_SAMPLES with instruction context.
            for (MethodNode mn : cn.methods) {
                AbstractInsnNode insn = mn.instructions.getFirst();
                while (insn != null) {
                    if (isLdc08(insn)) {
                        int n = ldc08Count.incrementAndGet();
                        if (n <= MAX_SAMPLES) {
                            ldc08Samples.add(dumpContext(className, mn, insn));
                        }
                    }
                    insn = insn.getNext();
                }
            }

            boolean anyPatched = false;
            for (MethodNode mn : cn.methods) {
                if (tryPatchMethod(loader, cn, mn)) {
                    anyPatched = true;
                    patchedClasses.add(className + "." + mn.name + mn.desc);
                    System.out.println("[SprintInjector] PATCHED "
                        + className + "." + mn.name + mn.desc);
                }
            }
            if (!anyPatched) return null;

            ClassWriter cw = new SafeClassWriter(cr, loader);
            cn.accept(cw);
            return cw.toByteArray();
        } catch (Throwable t) {
            System.err.println("[SprintInjector] OmniSprintTransformer failed on " + className + ": " + t);
            return null;
        }
    }

    private boolean tryPatchMethod(ClassLoader loader, ClassNode cn, MethodNode mn) {
        InsnList insns = mn.instructions;
        AbstractInsnNode insn = insns.getFirst();
        boolean patchedHere = false;

        while (insn != null) {
            AbstractInsnNode next = insn.getNext();
            SprintGateMatch m = matchSprintGate(insn);
            if (m != null) {
                patchAttempts.add(cn.name + "." + mn.name + " (movementInput="
                    + m.miGet.owner + "." + m.miGet.name + ", forward="
                    + m.forwardGet.owner + "." + m.forwardGet.name + ")");
                applyPatch(insns, m);
                patchedHere = true;
            }
            insn = next;
        }
        return patchedHere;
    }

    /**
     * Match the sprint gate starting from an ALOAD 0:
     *   ALOAD 0
     *   GETFIELD * movementInput L*MovementInput;
     *   GETFIELD * moveForward F
     *   (FLOAD * | LDC float-constant)   ← threshold, either local var or inline LDC
     *   FCMPL or FCMPG
     *   IFLT or IFLE or IFGE or IFGT
     *
     * Returns null if any step doesn't match.
     */
    private static SprintGateMatch matchSprintGate(AbstractInsnNode insn) {
        if (!(insn instanceof VarInsnNode) || insn.getOpcode() != Opcodes.ALOAD) return null;
        if (((VarInsnNode) insn).var != 0) return null;

        AbstractInsnNode mi = insn.getNext();
        if (!(mi instanceof FieldInsnNode) || mi.getOpcode() != Opcodes.GETFIELD) return null;
        FieldInsnNode miGet = (FieldInsnNode) mi;
        if (!"movementInput".equals(miGet.name)) return null;

        AbstractInsnNode fwd = mi.getNext();
        if (!(fwd instanceof FieldInsnNode) || fwd.getOpcode() != Opcodes.GETFIELD) return null;
        FieldInsnNode fwdGet = (FieldInsnNode) fwd;
        if (!"moveForward".equals(fwdGet.name) || !"F".equals(fwdGet.desc)) return null;

        AbstractInsnNode threshold = fwd.getNext();
        if (threshold == null) return null;
        boolean isThreshold =
            (threshold instanceof VarInsnNode && threshold.getOpcode() == Opcodes.FLOAD)
            || (threshold instanceof LdcInsnNode && ((LdcInsnNode) threshold).cst instanceof Float);
        if (!isThreshold) return null;

        AbstractInsnNode cmp = threshold.getNext();
        if (cmp == null) return null;
        int cmpOp = cmp.getOpcode();
        if (cmpOp != Opcodes.FCMPL && cmpOp != Opcodes.FCMPG) return null;

        AbstractInsnNode br = cmp.getNext();
        if (!(br instanceof JumpInsnNode)) return null;
        int brOp = br.getOpcode();
        if (brOp != Opcodes.IFLT && brOp != Opcodes.IFLE
            && brOp != Opcodes.IFGE && brOp != Opcodes.IFGT) return null;

        return new SprintGateMatch(miGet, fwdGet, threshold, cmp, (JumpInsnNode) br);
    }

    private static void applyPatch(InsnList insns, SprintGateMatch m) {
        LabelNode skipLabel = m.br.label;

        InsnList rep = new InsnList();
        // Stack incoming to our patch: [forward] (still on stack from the
        // preceding ALOAD 0 + GETFIELD movementInput + GETFIELD moveForward,
        // which we DON'T remove — we only replace the threshold + compare + branch).
        rep.add(new InsnNode(Opcodes.FCONST_0));
        rep.add(new InsnNode(Opcodes.FCMPL));
        rep.add(new JumpInsnNode(Opcodes.IFEQ, skipLabel));     // forward == 0 → skip
        rep.add(new VarInsnNode(Opcodes.ALOAD, 0));
        rep.add(new FieldInsnNode(Opcodes.GETFIELD, m.miGet.owner, m.miGet.name, m.miGet.desc));
        rep.add(new FieldInsnNode(Opcodes.GETFIELD, m.forwardGet.owner, "moveStrafe", "F"));
        rep.add(new InsnNode(Opcodes.FCONST_0));
        rep.add(new InsnNode(Opcodes.FCMPL));
        rep.add(new JumpInsnNode(Opcodes.IFEQ, skipLabel));     // strafe == 0 → skip

        AbstractInsnNode anchor = m.br.getNext();
        insns.remove(m.threshold);
        insns.remove(m.cmp);
        insns.remove(m.br);

        if (anchor != null) {
            insns.insertBefore(anchor, rep);
        } else {
            insns.add(rep);
        }
    }

    private static final class SprintGateMatch {
        final FieldInsnNode miGet;
        final FieldInsnNode forwardGet;
        final AbstractInsnNode threshold;  // FLOAD or LDC
        final AbstractInsnNode cmp;        // FCMPL or FCMPG
        final JumpInsnNode br;             // IFLT/IFLE/IFGE/IFGT
        SprintGateMatch(FieldInsnNode miGet, FieldInsnNode forwardGet,
                        AbstractInsnNode threshold, AbstractInsnNode cmp, JumpInsnNode br) {
            this.miGet = miGet;
            this.forwardGet = forwardGet;
            this.threshold = threshold;
            this.cmp = cmp;
            this.br = br;
        }
    }

    public List<String> getPatchedClasses() { return List.copyOf(patchedClasses); }
    public List<String> getPatchAttempts()  { return List.copyOf(patchAttempts); }
    public int getLdc08Count() { return ldc08Count.get(); }
    public List<String> getLdc08Samples() { return List.copyOf(ldc08Samples); }

    private static boolean isLdc08(AbstractInsnNode insn) {
        if (!(insn instanceof LdcInsnNode)) return false;
        Object cst = ((LdcInsnNode) insn).cst;
        return (cst instanceof Float) && ((Float) cst).floatValue() == 0.8f;
    }

    /**
     * Dump a window of instructions around the given LDC. Uses ASM's
     * Textifier for the standard mnemonic format. 5 before + LDC + 5 after.
     */
    private static String dumpContext(String className, MethodNode mn, AbstractInsnNode at) {
        AbstractInsnNode start = at;
        for (int i = 0; i < 5 && start.getPrevious() != null; i++) start = start.getPrevious();
        AbstractInsnNode end = at;
        for (int i = 0; i < 5 && end.getNext() != null; i++) end = end.getNext();

        Textifier text = new Textifier();
        TraceMethodVisitor mv = new TraceMethodVisitor(text);
        AbstractInsnNode cur = start;
        while (cur != null) {
            cur.accept(mv);
            if (cur == end) break;
            cur = cur.getNext();
        }
        StringWriter sw = new StringWriter();
        PrintWriter pw = new PrintWriter(sw);
        text.print(pw);
        pw.flush();

        return "  in " + className + "." + mn.name + mn.desc + ":\n" + sw.toString();
    }

    /**
     * ClassWriter that uses the supplied loader (not the current thread's
     * context loader) when computing common super-classes during frame
     * recomputation. Critical when the class being patched is from an
     * obfuscated, custom-classloader-loaded namespace (Lunar/Minecraft).
     *
     * Public so {@link DiagonalBoostTransformer} can reuse it.
     */
    static final class SafeClassWriter extends ClassWriter {
        private final ClassLoader loader;

        SafeClassWriter(ClassReader cr, ClassLoader loader) {
            super(cr, ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS);
            this.loader = loader != null ? loader : ClassLoader.getSystemClassLoader();
        }

        @Override
        protected String getCommonSuperClass(String type1, String type2) {
            try {
                Class<?> c1 = Class.forName(type1.replace('/', '.'), false, loader);
                Class<?> c2 = Class.forName(type2.replace('/', '.'), false, loader);
                if (c1.isAssignableFrom(c2)) return type1;
                if (c2.isAssignableFrom(c1)) return type2;
                if (c1.isInterface() || c2.isInterface()) return "java/lang/Object";
                do {
                    c1 = c1.getSuperclass();
                } while (c1 != null && !c1.isAssignableFrom(c2));
                return c1 != null ? c1.getName().replace('.', '/') : "java/lang/Object";
            } catch (Throwable e) {
                return "java/lang/Object";
            }
        }
    }
}
