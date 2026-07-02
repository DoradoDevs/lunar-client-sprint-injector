package com.sprintinjector.agent;

import java.lang.instrument.ClassFileTransformer;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.List;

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
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * Diagonal speed boost.
 *
 * Lunar Client's own sprint toggle already handles straight-line forward
 * sprint. This transformer adds a 1.15× speed multiplier specifically for
 * DIAGONAL sprint — when the player is moving along W+A / W+D / S+A / S+D
 * while sprinting on the ground. Pure forward / backward / strafe sprint
 * stay at vanilla speed.
 *
 * Patch target: {@code net/minecraft/entity/EntityLivingBase.moveEntityWithHeading(FF)V}.
 *
 * Specifically, right before the {@code INVOKEVIRTUAL moveFlying(strafe, forward, walkMult)}
 * call, we inject a runtime check that conditionally multiplies the
 * walkMult on the stack by 1.15. Stack invariant is preserved (both
 * branches end at the {@code done} label with the same stack layout).
 *
 * Conditions for the boost to apply (all must be true at the call site):
 *   - strafe != 0     (the player is strafing)
 *   - forward != 0    (the player is moving forward or backward)
 *   - this.isSprinting()
 *   - this.onGround
 *
 * Net effect: diagonal sprint on ground = 1.15× vanilla sprint speed.
 * Everything else unchanged.
 */
public final class DiagonalBoostTransformer implements ClassFileTransformer {

    private static final String TARGET_CLASS  = "net/minecraft/entity/EntityLivingBase";
    private static final String TARGET_METHOD = "moveEntityWithHeading";
    private static final String TARGET_DESC   = "(FF)V";
    private static final String MOVE_FLYING   = "moveFlying";
    private static final String MOVE_FLYING_DESC = "(FFF)V";
    // Boost factor is read at runtime via System.getProperty("sprintinjector.diagonalBoost")
    // so the GUI slider can tune it live without a re-patch.
    //
    // We can't use GETSTATIC on our own Config class — Lunar uses an isolated
    // classloader (IchorPipeline/Genesis) for Minecraft classes that doesn't
    // delegate to the system classloader where agent.jar lives. java.lang.System
    // is in the bootstrap classloader which IS visible from every other loader,
    // so it's the only safe carrier for the value.
    //
    // ConfigWatcher writes Float.toString(value) to the property when config.json
    // changes; the bytecode reads + parses on every diagonal-sprint tick.
    private static final String BOOST_PROP_KEY     = "sprintinjector.diagonalBoost";
    private static final String BOOST_PROP_DEFAULT = "1.15";

    private final List<String> patched = new ArrayList<>();

    @Override
    public byte[] transform(
        ClassLoader loader,
        String className,
        Class<?> classBeingRedefined,
        ProtectionDomain pd,
        byte[] classfileBuffer
    ) {
        if (className == null) return null;
        if (!TARGET_CLASS.equals(className)) return null;

        try {
            ClassReader cr = new ClassReader(classfileBuffer);
            ClassNode cn = new ClassNode();
            cr.accept(cn, 0);

            boolean anyPatched = false;
            for (MethodNode mn : cn.methods) {
                if (!TARGET_METHOD.equals(mn.name) || !TARGET_DESC.equals(mn.desc)) continue;
                int hits = injectAtMoveFlyingCalls(mn);
                if (hits > 0) {
                    anyPatched = true;
                    patched.add(className + "." + mn.name + mn.desc + " (" + hits + " call sites)");
                    System.out.println("[SprintInjector] DIAGONAL BOOST PATCHED "
                        + className + "." + mn.name + mn.desc
                        + " (" + hits + " moveFlying call sites)");
                }
            }

            if (!anyPatched) return null;

            ClassWriter cw = new OmniSprintTransformer.SafeClassWriter(cr, loader);
            cn.accept(cw);
            return cw.toByteArray();
        } catch (Throwable t) {
            System.err.println("[SprintInjector] DiagonalBoostTransformer failed on " + className + ": " + t);
            return null;
        }
    }

    /**
     * Find every {@code INVOKEVIRTUAL * moveFlying (FFF)V} call in the
     * method and inject our boost-conditional code right before it.
     *
     * Stack at injection point: {@code [this, strafe, forward, walkMult]}
     * (set up by the caller in preparation for the moveFlying call).
     * After injection: same stack shape, with walkMult possibly multiplied
     * by {@link #BOOST_FACTOR}.
     */
    private int injectAtMoveFlyingCalls(MethodNode mn) {
        int hits = 0;
        AbstractInsnNode insn = mn.instructions.getFirst();
        while (insn != null) {
            AbstractInsnNode next = insn.getNext();
            if (insn instanceof MethodInsnNode) {
                MethodInsnNode m = (MethodInsnNode) insn;
                if (m.getOpcode() == Opcodes.INVOKEVIRTUAL
                    && MOVE_FLYING.equals(m.name)
                    && MOVE_FLYING_DESC.equals(m.desc)) {
                    mn.instructions.insertBefore(insn, buildBoostCheck());
                    hits++;
                }
            }
            insn = next;
        }
        return hits;
    }

    /**
     * Build the instruction block that conditionally boosts the walkMult on
     * the stack. Stack invariant: {@code [this, strafe, forward, walkMult]}
     * in, same out (walkMult possibly multiplied by 1.15).
     */
    private static InsnList buildBoostCheck() {
        LabelNode noBoost = new LabelNode();
        LabelNode done    = new LabelNode();

        InsnList code = new InsnList();
        // Check: strafe != 0  (strafe is param at local slot 1)
        code.add(new VarInsnNode(Opcodes.FLOAD, 1));
        code.add(new InsnNode(Opcodes.FCONST_0));
        code.add(new InsnNode(Opcodes.FCMPL));
        code.add(new JumpInsnNode(Opcodes.IFEQ, noBoost));
        // Check: forward != 0  (forward is param at local slot 2)
        code.add(new VarInsnNode(Opcodes.FLOAD, 2));
        code.add(new InsnNode(Opcodes.FCONST_0));
        code.add(new InsnNode(Opcodes.FCMPL));
        code.add(new JumpInsnNode(Opcodes.IFEQ, noBoost));
        // Check: this.isSprinting()
        code.add(new VarInsnNode(Opcodes.ALOAD, 0));
        code.add(new MethodInsnNode(
            Opcodes.INVOKEVIRTUAL,
            "net/minecraft/entity/Entity",
            "isSprinting",
            "()Z",
            false
        ));
        code.add(new JumpInsnNode(Opcodes.IFEQ, noBoost));
        // Check: this.onGround
        code.add(new VarInsnNode(Opcodes.ALOAD, 0));
        code.add(new FieldInsnNode(
            Opcodes.GETFIELD,
            "net/minecraft/entity/Entity",
            "onGround",
            "Z"
        ));
        code.add(new JumpInsnNode(Opcodes.IFEQ, noBoost));
        // All checks passed — multiply walkMult (top of stack) by the runtime
        // value of System.getProperty("sprintinjector.diagonalBoost", "1.15").
        code.add(new LdcInsnNode(BOOST_PROP_KEY));
        code.add(new LdcInsnNode(BOOST_PROP_DEFAULT));
        code.add(new MethodInsnNode(Opcodes.INVOKESTATIC,
            "java/lang/System", "getProperty",
            "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;", false));
        code.add(new MethodInsnNode(Opcodes.INVOKESTATIC,
            "java/lang/Float", "parseFloat",
            "(Ljava/lang/String;)F", false));
        code.add(new InsnNode(Opcodes.FMUL));
        code.add(new JumpInsnNode(Opcodes.GOTO, done));
        // No-boost path: walkMult stays unchanged
        code.add(noBoost);
        code.add(done);
        return code;
    }

    public List<String> getPatched() { return List.copyOf(patched); }
}
