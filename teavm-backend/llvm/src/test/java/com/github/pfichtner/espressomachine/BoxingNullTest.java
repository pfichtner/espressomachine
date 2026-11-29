package com.github.pfichtner.espressomachine;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.teavm.model.BasicBlock;
import org.teavm.model.ClassHolder;
import org.teavm.model.MethodDescriptor;
import org.teavm.model.MethodHolder;
import org.teavm.model.MethodReference;
import org.teavm.model.MutableClassHolderSource;
import org.teavm.model.Program;
import org.teavm.model.ValueType;
import org.teavm.model.Variable;
import org.teavm.model.instructions.InvokeInstruction;
import org.teavm.model.instructions.NullConstantInstruction;
import org.teavm.model.instructions.PutElementInstruction;
import org.teavm.model.instructions.ArrayElementType;

/**
 * Guards the boxed-null suppression in {@link LlvmMethodEmitter#collectBoxedNulls}. A null is a
 * dead boxed stub only when its spliced element index is a varargs element AND it has no
 * standalone object use. An ordinary null whose index merely collides with some primitive is
 * never a varargs element, so it is never suppressed; and a null that also escapes as a real
 * object keeps its own value under a distinct {@code %bn} name instead of the primitive slot.
 *
 * <p>The first three tests check the pure predicate {@code isBoxedNull}; the last exercises the
 * full {@code collectVarargs} + {@code collectBoxedNulls} pipeline on a real {@link Program} and
 * asserts which nulls are suppressed (recorded in {@code boxedNulls}) versus emitted
 * (recorded in {@code boxedNullNames} under a {@code %bn} name).
 */
class BoxingNullTest {

    @Test
    void splicedVarargsElementIsSuppressed() {
        // A boxed varargs element with no standalone object use: its primitive stands in
        // for the null, so the null is dead.
        assertTrue(LlvmMethodEmitter.isBoxedNull(varargs(7), 7, false));
    }

    @Test
    void varargsElementWithStandaloneUseSurvives() {
        // A boxed value that also escapes as a real object must keep its null.
        assertFalse(LlvmMethodEmitter.isBoxedNull(varargs(7), 7, true));
    }

    @Test
    void ordinaryNullCollidingWithPrimitiveSurvives() {
        // An index that merely collides with a primitive var is not a varargs element,
        // so the null is never suppressed.
        assertFalse(LlvmMethodEmitter.isBoxedNull(new HashSet<>(), 7, false));
    }

    @Test
    void collectBoxedNullsDistinguishesDeadFromEscaping() throws Exception {
        // Two nulls spliced into one varargs array. nullA is dead (nothing else reads it, so
        // its primitive stands in and the null is suppressed); nullB also escapes as an object
        // argument, so it must keep its null under a distinct %bn name rather than the slot.
        Program program = new Program();
        BasicBlock bb = program.createBasicBlock();
        Variable format = program.createVariable();
        Variable arr = program.createVariable();
        Variable nullA = program.createVariable();
        Variable nullB = program.createVariable();

        NullConstantInstruction nA = new NullConstantInstruction();
        nA.setReceiver(nullA);
        bb.add(nA);
        NullConstantInstruction nB = new NullConstantInstruction();
        nB.setReceiver(nullB);
        bb.add(nB);

        PutElementInstruction pA = new PutElementInstruction(ArrayElementType.OBJECT);
        pA.setArray(arr);
        pA.setIndex(program.createVariable());
        pA.setValue(nullA);
        bb.add(pA);
        PutElementInstruction pB = new PutElementInstruction(ArrayElementType.OBJECT);
        pB.setArray(arr);
        pB.setIndex(program.createVariable());
        pB.setValue(nullB);
        bb.add(pB);

        // nullB also escapes as an object argument -> it has a standalone use.
        InvokeInstruction drain = new InvokeInstruction();
        drain.setMethod(new MethodReference("com.example.Drain",
            new MethodDescriptor("drain",
                ValueType.object("java.lang.Object"), ValueType.VOID)));
        drain.setArguments(nullB);
        bb.add(drain);
        // The array is the last argument of a varargs call, marking it a varargs array.
        InvokeInstruction printf = new InvokeInstruction();
        printf.setMethod(new MethodReference("com.github.pfichtner.espressomachine.api.Serial",
            new MethodDescriptor("printf",
                ValueType.object("java.lang.String"),
                ValueType.arrayOf(ValueType.object("java.lang.Object")), ValueType.VOID)));
        printf.setArguments(format, arr);
        bb.add(printf);

        // The emitter needs a bound method so getReference() resolves; a non-static, non-main
        // signature keeps varIndexShift at 0.
        LlvmModuleEmitter module = new LlvmModuleEmitter(
            new MutableClassHolderSource(), new LinkedHashMap<>(),
            new LinkedHashMap<>(), new LinkedHashMap<>(), null);
        ClassHolder cls = new ClassHolder("com.example.User");
        MethodHolder method = new MethodHolder("user", ValueType.VOID, ValueType.object("java.lang.Object"));
        cls.addMethod(method);
        method.setProgram(program);
        LlvmMethodEmitter emitter = new LlvmMethodEmitter(new StringBuilder(), program, method, module);

        invoke(emitter, "collectVarargs");
        invoke(emitter, "collectBoxedNulls");

        Set<Integer> boxedNulls = read(emitter, "boxedNulls");
        Map<Integer, String> boxedNullNames = read(emitter, "boxedNullNames");

        // The dead spliced null is suppressed: recorded, never emitted.
        assertTrue(boxedNulls.contains(nullA.getIndex()));
        assertFalse(boxedNullNames.containsKey(nullA.getIndex()));
        // The escaping null is emitted under a distinct %bn name, not suppressed.
        assertFalse(boxedNulls.contains(nullB.getIndex()));
        assertTrue(boxedNullNames.containsKey(nullB.getIndex()));
        assertTrue(boxedNullNames.get(nullB.getIndex()).startsWith("%bn"));
    }

    private static void invoke(Object target, String method) throws Exception {
        Method m = target.getClass().getDeclaredMethod(method);
        m.setAccessible(true);
        m.invoke(target);
    }

    @SuppressWarnings("unchecked")
    private static <T> T read(Object target, String field) throws Exception {
        Field f = target.getClass().getDeclaredField(field);
        f.setAccessible(true);
        return (T) f.get(target);
    }

    private static HashSet<Integer> varargs(int... rawIndices) {
        HashSet<Integer> s = new HashSet<>();
        for (int i : rawIndices) s.add(i);
        return s;
    }
}
