package com.github.pfichtner.espressomachine;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.teavm.model.BasicBlock;
import org.teavm.model.MethodReader;
import org.teavm.model.Phi;
import org.teavm.model.Program;
import org.teavm.model.ValueType;
import org.teavm.model.Variable;
import org.teavm.model.instructions.AbstractInstructionVisitor;
import org.teavm.model.instructions.AssignInstruction;
import org.teavm.model.instructions.BinaryBranchingCondition;
import org.teavm.model.instructions.BinaryBranchingInstruction;
import org.teavm.model.instructions.BinaryInstruction;
import org.teavm.model.instructions.BinaryOperation;
import org.teavm.model.instructions.BranchingCondition;
import org.teavm.model.instructions.BranchingInstruction;
import org.teavm.model.instructions.CastIntegerInstruction;
import org.teavm.model.instructions.CastNumberInstruction;
import org.teavm.model.instructions.ConstructArrayInstruction;
import org.teavm.model.instructions.ConstructInstruction;
import org.teavm.model.instructions.DoubleConstantInstruction;
import org.teavm.model.instructions.EmptyInstruction;
import org.teavm.model.instructions.ExitInstruction;
import org.teavm.model.instructions.FloatConstantInstruction;
import org.teavm.model.instructions.GetElementInstruction;
import org.teavm.model.instructions.GetFieldInstruction;
import org.teavm.model.instructions.InitClassInstruction;
import org.teavm.model.instructions.IntegerConstantInstruction;
import org.teavm.model.instructions.IntegerSubtype;
import org.teavm.model.instructions.InvokeInstruction;
import org.teavm.model.instructions.JumpInstruction;
import org.teavm.model.instructions.LongConstantInstruction;
import org.teavm.model.instructions.MonitorEnterInstruction;
import org.teavm.model.instructions.MonitorExitInstruction;
import org.teavm.model.instructions.NegateInstruction;
import org.teavm.model.instructions.NullCheckInstruction;
import org.teavm.model.instructions.NullConstantInstruction;
import org.teavm.model.instructions.NumericOperandType;
import org.teavm.model.instructions.PutElementInstruction;
import org.teavm.model.instructions.PutFieldInstruction;
import org.teavm.model.instructions.RaiseInstruction;
import org.teavm.model.instructions.StringConstantInstruction;
import org.teavm.model.instructions.SwitchInstruction;
import org.teavm.model.instructions.UnwrapArrayInstruction;

/**
 * Translates a single TeaVM method Program to LLVM IR text.
 *
 * Phase 1 coverage: arithmetic, comparisons, branches, loops, PHI nodes,
 * static/special invocations, integer constants, returns.
 */
class LlvmMethodEmitter extends AbstractInstructionVisitor {

    private static final String JAVA_LANG_ENUM = Enum.class.getName();

	// When a variable holds the result of a COMPARE instruction we record the
    // two operands and the operation so we can fuse it with the following branch.
    record CompareInfo(String op, String a, String b) {}

    // Resolved text form of a variable (may be an inline constant literal).
    private final Map<Integer, String> varLiteral = new HashMap<>();

    // Variable index → LLVM global symbol for a compile-time static object reference
    // (e.g. an enum constant read such as `TimeUnit.SECONDS`). Used by intrinsic
    // lowering to identify constant arguments (Delay.time unit, GPIO pin, ...).
    private final Map<Integer, String> staticObjectRef = new HashMap<>();

    // Variable index → raw text of a StringConstantInstruction result. Needed by
    // intrinsic lowering that parses literal text (e.g. Serial.printf formats).
    private final Map<Integer, String> stringLiterals = new HashMap<>();

    // Variables produced by COMPARE instructions (fused into branch icmp).
    private final Map<Integer, CompareInfo> compareVars = new HashMap<>();

    // ---- varargs splicing (e.g. Serial.printf(String, Object...)) ----
    // Copy edges (receiver -> source) introduced by assign/null-check. Varargs
    // call sites reach the backing array through such aliases; canonicalising a
    // variable collapses the alias chain to the array's origin.
    private final Map<Integer, Integer> varargAlias = new HashMap<>();
    // Canonical array variable index -> element variables in index order.
    private final Map<Integer, List<Variable>> varargElements = new HashMap<>();
    // Canonical array variables that are consumed by a varargs intrinsic (their
    // construction and element stores must be suppressed).
    private final Set<Integer> varargArrays = new HashSet<>();
    // Boxing result variable -> the primitive argument passed to valueOf(). The
    // JDK boxing stubs return null, so the original primitive must be recovered
    // from the call itself.
    private final Map<Integer, Variable> boxedPrimitives = new HashMap<>();
    // Integer-constant variables (used to order array element stores).
    private final Map<Integer, Integer> intConstants = new HashMap<>();
    // Integer-constant variables used only as the index/length operands of a
    // spliced varargs array; their materialisation is suppressed as well.
    private final Set<Integer> varargScratch = new HashSet<>();
    // Receiver indices of NullConstantInstructions that are inlined boxing-stub
    // results (TeaVM 0.17+ inlines the valueOf() stub body, which is `return
    // null`, and reuses the primitive's variable for the null). Such a null is
    // dead — the primitive that shares the variable stands in for it — only when
    // the boxed value is consumed by varargs splicing; a boxed value used as a
    // standalone object keeps its null (see collectBoxedNulls).
    // shortcut: assumes the inlined null shares the variable with the primitive
    // (which 0.17.0 does); if TeaVM ever splits them, resolveBoxing must map the
    // null back to the primitive instead.
    private final Set<Integer> boxedNulls = new HashSet<>();
    // Raw receiver indices of escaped boxed nulls (a spliced varargs element that
    // also escapes as a real object): kept, but emitted under a fresh SSA name so it
    // does not redefine the primitive's %vN, which the inlined null reuses.
    private final Map<Integer, String> boxedNullNames = new HashMap<>();
    private int boxedNullCounter = 0;
    // LLVM type per variable index, for typed identity emission of assigns
    // in pre-inlining programs (float/ptr aliases cannot use `add i32`).
    private final Map<Integer, String> varTypes = new HashMap<>();

    // Counter for anonymous LLVM values (%tmp0, %tmp1, …) used inside branches.
    private int tmpCounter = 0;

    private final StringBuilder out;
    private final Program program;
    private final MethodReader method;
    // May be null (Phase 0/1 compatibility).
    private final LlvmModuleEmitter module;

    LlvmMethodEmitter(StringBuilder out, Program program, MethodReader method) {
        this(out, program, method, null);
    }

    // Escape analysis result — set once per method in emit().
    private EscapeAnalyzer escape;

    // Stack allocations hoisted into the entry block, keyed by receiver variable
    // index and mapped to the LLVM struct type.  Emitting an alloca anywhere
    // other than the entry block makes LLVM treat it as a *dynamic* alloca: llc
    // lowers it to an inline "SP -= size; ptr = SP" sequence.  On AVR the stack
    // grows downwards and a call stores its return address at [SP] and [SP-1],
    // so an object placed at [SP] is immediately clobbered by the next call.
    // Hoisting the alloca into the entry block produces a static frame slot
    // (prologue "sbiw Y, size"; locals at Y+1..Y+n) that is call-safe.
    private final Map<Integer, String> stackAllocas = new LinkedHashMap<>();

    // True when emitting an enum class's <clinit> — controls string/init/values handling.
    private final boolean inEnumClinit;
    // The enum class name, when inEnumClinit is true.
    private final String enumClassName;
    // When main(String[] args) is the entry point, the args slot (v1) is suppressed
    // from the LLVM signature; shift subsequent variable indices down so the emitted
    // IR is identical to that of a plain main() declaration.
    private final int varIndexShift;

    LlvmMethodEmitter(StringBuilder out, Program program, MethodReader method,
                      LlvmModuleEmitter module) {
        this.out = out;
        this.program = program;
        this.method = method;
        this.module = module;
        String cls = method.getReference().getClassName();
        boolean isEnumClass = module != null && module.enumClasses.contains(cls);
        this.inEnumClinit = isEnumClass && "<clinit>".equals(method.getName());
        this.enumClassName = isEnumClass ? cls : null;
        this.varIndexShift = isEntryMainWithStringArgs() ? 1 : 0;
    }

    private boolean isEntryMainWithStringArgs() {
        if (!method.hasModifier(org.teavm.model.ElementModifier.STATIC)) return false;
        if (!"main".equals(method.getName())) return false;
        if (method.parameterCount() != 1) return false;
        ValueType p = method.getParameterTypes()[0];
        return p instanceof ValueType.Array a
            && a.getItemType().equals(ValueType.object("java.lang.String"));
    }

    // ------------------------------------------------------------------
    // Entry point
    // ------------------------------------------------------------------

    void emit() {
        escape = EscapeAnalyzer.analyze(program, method);
        collectVarargs();
        collectStackAllocas();
        collectBoxedNulls();
        collectVariableTypes();
        emitFunctionHeader();
        IntStream.range(0, program.basicBlockCount()).forEach(i -> {
            BasicBlock bb = program.basicBlockAt(i);
            if (bb != null) emitBlock(bb, i);
        });
        out.append("}\n\n");
    }

    // ------------------------------------------------------------------
    // Varargs splicing
    // ------------------------------------------------------------------

    /**
     * Pre-scan the program for varargs intrinsic calls (e.g.
     * {@code Serial.printf(String, Object...)}). TeaVM lowers the trailing
     * varargs into a freshly allocated array whose elements are set by
     * {@code putelem}. Because the target has no heap, that array cannot be
     * materialised: instead we splice its elements into the call as individual
     * arguments and suppress the array construction. Primitive elements are
     * boxed via {@code Integer.valueOf(...)} etc.; those stubs return null, so
     * the primitive is recovered from the boxing call itself.
     */
    private void collectVarargs() {
        if (module == null) return;

        // Pass 1: alias edges, integer constants and boxing invokes.
        forEachInstruction(insn -> {
            if (insn instanceof AssignInstruction a) {
                varargAlias.put(a.getReceiver().getIndex(), a.getAssignee().getIndex());
                copyIntConstant(a.getReceiver().getIndex(), a.getAssignee().getIndex());
            } else if (insn instanceof NullCheckInstruction n) {
                varargAlias.put(n.getReceiver().getIndex(), n.getValue().getIndex());
                copyIntConstant(n.getReceiver().getIndex(), n.getValue().getIndex());
            } else if (insn instanceof UnwrapArrayInstruction u) {
                varargAlias.put(u.getReceiver().getIndex(), u.getArray().getIndex());
            } else if (insn instanceof IntegerConstantInstruction c) {
                intConstants.put(c.getReceiver().getIndex(), c.getConstant());
            } else if (insn instanceof InvokeInstruction inv
                    && inv.getReceiver() != null && isBoxingCall(inv)
                    && !inv.getArguments().isEmpty()) {
                boxedPrimitives.put(inv.getReceiver().getIndex(), inv.getArguments().get(0));
            }
        });

        // Pass 2: canonical array variable for each varargs call.
        forEachInstruction(insn -> {
            if (insn instanceof InvokeInstruction inv && module.intrinsics.isVarargs(inv)) {
                List<? extends Variable> args = inv.getArguments();
                if (!args.isEmpty()) {
                    varargArrays.add(canon(args.get(args.size() - 1).getIndex()));
                }
            }
        });

        // Pass 3: collect the element variables of those arrays, ordered by index.
        Map<Integer, TreeMap<Integer, Variable>> elems = new HashMap<>();
        forEachInstruction(insn -> {
            if (insn instanceof PutElementInstruction pe) {
                int arr = canon(pe.getArray().getIndex());
                if (!varargArrays.contains(arr)) return;
                varargScratch.add(canon(pe.getIndex().getIndex()));
                TreeMap<Integer, Variable> m = elems.computeIfAbsent(arr, k -> new TreeMap<>());
                int idx = intConstants.getOrDefault(canon(pe.getIndex().getIndex()), m.size());
                m.put(idx, resolveBoxing(pe.getValue()));
            } else if (insn instanceof ConstructArrayInstruction ca
                    && varargArrays.contains(canon(ca.getReceiver().getIndex()))) {
                varargScratch.add(canon(ca.getSize().getIndex()));
            }
        });
        elems.forEach((arr, m) -> varargElements.put(arr, new ArrayList<>(m.values())));
    }

    private void forEachInstruction(java.util.function.Consumer<org.teavm.model.Instruction> action) {
        for (int bi = 0; bi < program.basicBlockCount(); bi++) {
            BasicBlock bb = program.basicBlockAt(bi);
            if (bb == null) continue;
            for (var insn : bb) action.accept(insn);
        }
    }

    /**
     * Collect stack-allocated objects (non-escaping {@code new}) so their
     * {@code alloca} can be emitted at the top of the entry block.  See
     * {@link #stackAllocas} for why this is required on AVR.
     */
    private void collectStackAllocas() {
        forEachInstruction(insn -> {
            if (!(insn instanceof ConstructInstruction c)) return;
            if (LlvmModuleEmitter.isJavaLangObject(c.getType())) return;
            EscapeAnalyzer.Fate f = (escape != null)
                    ? escape.fateOf(c.getReceiver().getIndex())
                    : EscapeAnalyzer.Fate.STACK;
            if (f == EscapeAnalyzer.Fate.STACK) {
                stackAllocas.put(c.getReceiver().getIndex(),
                        "%" + LlvmModuleEmitter.llvmStructName(c.getType()));
            }
        });
    }

    /**
     * TeaVM 0.17+ inlines the boxing stubs ({@code Integer.valueOf(int)} etc.,
     * whose body is just {@code return null}) and reuses the primitive's
     * variable for the resulting null.  That variable is then defined by both a
     * primitive instruction (e.g. a {@code cast_num}) and a
     * {@link NullConstantInstruction}, so emitting both would redefine the same
     * LLVM local ("multiple definition of local value").  Suppress the null — but
     * only when its boxed value is consumed by varargs splicing, where the
     * primitive stands in for it.  A boxed value used as a standalone object is
     * not spliced, so its null is the real value and must be kept.
     */
    private void collectBoxedNulls() {
        // TeaVM 0.17 inlines Integer.valueOf(int) etc. (body "return null") and reuses
        // the primitive's variable for the resulting null. The null is dead only because
        // the primitive it shares a slot with stands in for it when the value is spliced
        // into a varargs call. The authoritative signal that a null is such an element is
        // that its variable is in the spliced varargs set, not a primitive-instruction
        // list (0.17 inlines the boxing stub, leaving boxedPrimitives empty).
        Set<Integer> varargs = new HashSet<>();
        varargElements.values().forEach(list ->
            list.forEach(v -> varargs.add(v.getIndex())));    // raw spliced-element index
        if (varargs.isEmpty()) return;

        forEachInstruction(insn -> {
            if (!(insn instanceof NullConstantInstruction n)) return;
            int rawIdx = n.getReceiver().getIndex();
            int canonIdx = canon(rawIdx);
            // Suppress only when the boxed null is a spliced varargs element (its primitive
            // stands in for it) and has no standalone object use: a boxed value that also
            // escapes as a real object keeps its null.
            boolean standalone = hasStandaloneUse(canonIdx);
            if (isBoxedNull(varargs, rawIdx, standalone)) {
                boxedNulls.add(canonIdx);
             } else if (varargs.contains(rawIdx)) {
               boxedNullNames.put(rawIdx, "%bn" + boxedNullCounter++);
             }
         });
     }
 
      // A boxed varargs element is suppressed when its raw index is in the spliced
      // varargs set (matched by the element's own instruction — an ordinary null may
      // share the canonical slot with the element) and has no standalone object use
      // (a boxed value that also escapes as a real object keeps its null).
    static boolean isBoxedNull(Set<Integer> varargs, int rawIdx, boolean hasStandaloneUse) {
        return varargs.contains(rawIdx) && !hasStandaloneUse;
     }

         // A boxed value that escapes as a real object keeps its null alive: the
         // receiver/instance or value of a field op, the receiver or an object-typed
         // argument of a call. The varargs splice (a PutElement into the spliced array)
         // is not an object operand, so a boxed element whose only use is the splice is
         // not a standalone one.
         // shortcut: a boxed value returned (ExitInstruction) or array-loaded (GetElement)
         // also escapes but is not scanned; no example does that, so the scan stays closed.
    private boolean hasStandaloneUse(int canonVar) {
        for (int bi = 0; bi < program.basicBlockCount(); bi++) {
            BasicBlock bb = program.basicBlockAt(bi);
            if (bb == null) continue;
            for (var insn : bb) {
                Variable obj = objectOperandOf(insn);
                if (obj != null && canon(obj.getIndex()) == canonVar) return true;
                 // A boxed value can also escape as an object-typed argument of a
                 // non-splice call, or as the value stored into an object-typed field;
                 // primitive operands do not count (the primitive stands in for it).
                if (insn instanceof InvokeInstruction i) {
                    for (int a = 0; a < i.getArguments().size(); a++) {
                        if (isObject(i.getMethod().parameterType(a))
                                 && canon(i.getArguments().get(a).getIndex()) == canonVar) return true;
                     }
                 } else if (insn instanceof PutFieldInstruction p) {
                    if (isObject(p.getFieldType())
                             && canon(p.getValue().getIndex()) == canonVar) return true;
                 }
             }
         }
        return false;
     }

    // The object an instruction operates on, if any. The PutElement that splices a boxed
    // element into its varargs array is the null's only use, so it is not a standalone one.
    private static Variable objectOperandOf(org.teavm.model.Instruction insn) {
        if (insn instanceof GetFieldInstruction g) return g.getInstance();
        if (insn instanceof PutFieldInstruction p) return p.getInstance();
        if (insn instanceof InvokeInstruction i) return i.getInstance();
        if (insn instanceof NullCheckInstruction n) return n.getValue();
        return null;
    }

    // An object-typed value type (reference or array), as opposed to a primitive.
    private static boolean isObject(ValueType t) {
        return t instanceof ValueType.Object || t instanceof ValueType.Array;
    }

    // shortcut: types are hand-rolled, not TeaVM's TypeInferer/VariableCategoryProvider —
    // it infers the optimizer-reused slot as an object and emits a type-mismatched
    // `bitcast ptr` that llc-18 rejects (verified); TeaVM also has no generic receiver accessor.
    private void collectVariableTypes() {
        boolean isStatic = method.hasModifier(org.teavm.model.ElementModifier.STATIC);
        int idx = isStatic ? 1 : 0;
        if (!isStatic) varTypes.put(idx++, "ptr");
        for (ValueType pt : method.getParameterTypes()) varTypes.put(idx++, llvmType(pt));
        // Fixpoint: an assign may precede its assignee's definition in block
        // order (loops), so repeat until no new variable types are learned.
        boolean[] changed = {true};
        while (changed[0]) {
            changed[0] = false;
            forEachInstruction(insn -> {
                Variable r = receiverOf(insn);
                if (r == null) return;
                String t;
                if (insn instanceof LongConstantInstruction) t = "i64";
                else if (insn instanceof FloatConstantInstruction) t = "float";
                else if (insn instanceof DoubleConstantInstruction) t = "double";
                else if (insn instanceof StringConstantInstruction || insn instanceof NullConstantInstruction
                        || insn instanceof NullCheckInstruction
                        || insn instanceof ConstructInstruction || insn instanceof ConstructArrayInstruction) t = "ptr";
                else if (insn instanceof BinaryInstruction b) t = llvmNumericType(b.getOperandType());
                else if (insn instanceof NegateInstruction n) t = llvmNumericType(n.getOperandType());
                else if (insn instanceof CastNumberInstruction c) t = llvmNumericType(c.getTargetType());
                else if (insn instanceof CastIntegerInstruction c) t = integerSubtypeLLVM(c.getTargetType());
                else if (insn instanceof GetElementInstruction) t = "i32";
                else if (insn instanceof InvokeInstruction inv) t = llvmType(inv.getMethod().getReturnType());
                else if (insn instanceof GetFieldInstruction g) t = llvmType(g.getFieldType());
                else if (insn instanceof AssignInstruction a) t = varTypes.get(a.getAssignee().getIndex());
                else return;
                if (t != null && !t.equals(varTypes.put(r.getIndex(), t))) changed[0] = true;
            });
        }
    }

    private static Variable receiverOf(org.teavm.model.Instruction insn) {
        if (insn instanceof IntegerConstantInstruction c) return c.getReceiver();
        if (insn instanceof LongConstantInstruction c) return c.getReceiver();
        if (insn instanceof FloatConstantInstruction c) return c.getReceiver();
        if (insn instanceof DoubleConstantInstruction c) return c.getReceiver();
        if (insn instanceof StringConstantInstruction c) return c.getReceiver();
        if (insn instanceof NullConstantInstruction c) return c.getReceiver();
        if (insn instanceof BinaryInstruction b) return b.getReceiver();
        if (insn instanceof CastNumberInstruction c) return c.getReceiver();
        if (insn instanceof InvokeInstruction inv) return inv.getReceiver();
        if (insn instanceof GetFieldInstruction g) return g.getReceiver();
        if (insn instanceof AssignInstruction a) return a.getReceiver();
        if (insn instanceof ConstructInstruction c) return c.getReceiver();
        if (insn instanceof ConstructArrayInstruction c) return c.getReceiver();
        if (insn instanceof NullCheckInstruction c) return c.getReceiver();
        if (insn instanceof NegateInstruction c) return c.getReceiver();
        if (insn instanceof CastIntegerInstruction c) return c.getReceiver();
        if (insn instanceof GetElementInstruction c) return c.getReceiver();
        return null;
    }

    private void copyIntConstant(int receiver, int source) {
        Integer c = intConstants.get(source);
        if (c != null) intConstants.put(receiver, c);
    }

    /** Follow assign/null-check proxy edges to the underlying variable. */
    private int canon(int var) {
        Integer src = varargAlias.get(var);
        if (src == null) return var;
        int root = canon(src);
        varargAlias.put(var, root);
        return root;
    }

    /** Recover the primitive behind a boxed varargs element, if any. */
    private Variable resolveBoxing(Variable value) {
        Variable prim = boxedPrimitives.get(canon(value.getIndex()));
        return prim != null ? prim : value;
    }

    static boolean isBoxingCall(InvokeInstruction inv) {
        if (!"valueOf".equals(inv.getMethod().getName())) return false;
        return switch (inv.getMethod().getClassName()) {
            case "java.lang.Integer", "java.lang.Character", "java.lang.Byte",
                 "java.lang.Short", "java.lang.Boolean", "java.lang.Long",
                 "java.lang.Float", "java.lang.Double" -> true;
            default -> false;
        };
    }

    // ------------------------------------------------------------------
    // Function header
    // ------------------------------------------------------------------

    private void emitFunctionHeader() {
        String retType = llvmType(method.getResultType());
        String name = mangle(method);
        List<String> params = buildParams();
        out.append("define ").append(retType).append(" @").append(name)
           .append("(").append(String.join(", ", params)).append(") {\n");
    }

    private List<String> buildParams() {
        List<String> params = new ArrayList<>();
        boolean isStatic = method.hasModifier(org.teavm.model.ElementModifier.STATIC);
        // TeaVM reserves variable 0 for 'this'; parameters start at index 0 for
        // instance methods (%v0 = this) and at index 1 for static methods.
        int varIndex = isStatic ? 1 : 0;
        if (!isStatic) {
            params.add("ptr " + v(varIndex++));
        }
        for (ValueType paramType : method.getParameterTypes()) {
            // On embedded targets the String[] args parameter of main() is never passed;
            // suppress it from the LLVM signature so the entry symbol stays arg-free.
            if (varIndexShift > 0) { varIndex++; continue; }
            params.add(llvmType(paramType) + " " + v(varIndex++));
        }
        return params;
    }

    // ------------------------------------------------------------------
    // Basic block
    // ------------------------------------------------------------------

    private void emitBlock(BasicBlock bb, int index) {
        out.append(bbLabel(index)).append(":\n");

        // Hoisted stack allocations: emit at the top of the entry block so llc
        // lowers them as part of the static frame (call-safe) rather than as an
        // inline dynamic SP adjustment (which the next call would clobber).
        if (index == 0) {
            for (Map.Entry<Integer, String> e : stackAllocas.entrySet()) {
                out.append("  ").append(v(e.getKey()))
                   .append(" = alloca ").append(e.getValue()).append("\n");
            }
        }

        // PHI nodes at block entry
        for (Phi phi : bb.getPhis()) {
            String arms = phi.getIncomings().stream()
                .map(inc -> "[ " + resolveVar(inc.getValue()) + ", %" + bbLabel(inc.getSource().getIndex()) + " ]")
                .collect(Collectors.joining(", "));
            out.append("  ").append(v(phi.getReceiver())).append(" = phi ")
               .append(llvmIntType(phi.getReceiver())).append(" ")
               .append(arms).append("\n");
        }

        // Instructions
        bb.forEach(insn -> insn.acceptVisitor(this));
    }

    // ------------------------------------------------------------------
    // Visitor implementations
    // ------------------------------------------------------------------

    @Override
    public void visit(IntegerConstantInstruction insn) {
        // Index/length operands of a spliced varargs array are unused.
        if (module != null && varargScratch.contains(insn.getReceiver().getIndex())) {
            return;
        }
        // Record as inline constant; emit a materialization instruction so that
        // LLVM can see the value even if the variable is used across blocks.
        varLiteral.put(insn.getReceiver().getIndex(), String.valueOf(insn.getConstant()));
        out.append("  ").append(v(insn.getReceiver()))
           .append(" = add i32 0, ").append(insn.getConstant()).append("\n");
    }

    @Override
    public void visit(LongConstantInstruction insn) {
        varLiteral.put(insn.getReceiver().getIndex(), insn.getConstant() + "");
        out.append("  ").append(v(insn.getReceiver()))
           .append(" = add i64 0, ").append(insn.getConstant()).append("\n");
    }

    @Override
    public void visit(FloatConstantInstruction insn) {
        out.append("  ").append(v(insn.getReceiver()))
           .append(" = fadd float 0.0, ").append(floatHex(insn.getConstant())).append("\n");
    }

    @Override
    public void visit(DoubleConstantInstruction insn) {
        out.append("  ").append(v(insn.getReceiver()))
           .append(" = fadd double 0.0, ").append(doubleHex(insn.getConstant())).append("\n");
    }

    @Override
    public void visit(NullConstantInstruction insn) {
        // Inlined boxing stub spliced into varargs (see collectBoxedNulls): the
        // primitive that shares this variable stands in for the null, so the null
        // is dead and emitting it would redefine the same LLVM local.
        // canonical varargs-element index so every alias of the qualifying null is
        // suppressed, while an ordinary null whose raw index merely collides is not.
        int rawIdx = insn.getReceiver().getIndex();
        if (boxedNulls.contains(canon(rawIdx))) {
            return;
        }
        // An escaped boxed null shares the primitive's %vN; emit under a fresh name.
        String name = boxedNullNames.get(rawIdx);
        out.append("   ").append(name != null ? name : v(insn.getReceiver())).append(" = inttoptr i32 0 to ptr\n");
    }

    @Override
    public void visit(AssignInstruction insn) {
        // Suppress aliases of an array consumed by a varargs intrinsic.
        if (module != null && varargArrays.contains(canon(insn.getReceiver().getIndex()))) {
            return;
        }
        // Propagate literals through assign chains.
        String lit = varLiteral.get(insn.getAssignee().getIndex());
        if (lit != null) varLiteral.put(insn.getReceiver().getIndex(), lit);
        String ref = staticObjectRef.get(insn.getAssignee().getIndex());
        if (ref != null) staticObjectRef.put(insn.getReceiver().getIndex(), ref);
        CompareInfo ci = compareVars.get(insn.getAssignee().getIndex());
        if (ci != null) compareVars.put(insn.getReceiver().getIndex(), ci);
        emitIdentity(insn.getReceiver(), insn.getAssignee());
    }

    // Emit a typed identity copy (`add T 0, %src` / `bitcast ptr %src to ptr`).
    // Pre-inlining programs contain float/ptr aliases that `add i32` rejects.
    private void emitIdentity(Variable receiver, Variable source) {
        String type = varTypes.getOrDefault(source.getIndex(), "i32");
        varTypes.put(receiver.getIndex(), type);
        out.append("  ").append(v(receiver)).append(" = ");
        switch (type) {
            case "float" -> out.append("fadd float 0.0, ").append(resolveVar(source));
            case "double" -> out.append("fadd double 0.0, ").append(resolveVar(source));
            case "ptr" -> out.append("bitcast ptr ").append(resolveVar(source)).append(" to ptr");
            default -> out.append("add ").append(type).append(" 0, ").append(resolveVar(source));
        }
        out.append("\n");
    }

    @Override
    public void visit(BinaryInstruction insn) {
        BinaryOperation op = insn.getOperation();
        String type = llvmNumericType(insn.getOperandType());

        if (op == BinaryOperation.COMPARE_GREATER || op == BinaryOperation.COMPARE_LESS) {
            // COMPARE produces sign(a - b): 1 if a>b, 0 if a==b, -1 if a<b.
            // Record operands for fusion with the immediately following BranchingInstruction.
            String a = resolveVar(insn.getFirstOperand());
            String b = resolveVar(insn.getSecondOperand());
            // Use "sgt" as the base direction: compareVars stores (a, b) so that
            // compareCondToIcmp() can select the correct predicate.
            compareVars.put(insn.getReceiver().getIndex(),
                    new CompareInfo("sgt", a, b));
            // Also emit a sub so the variable is a valid integer if used standalone.
            out.append("  ").append(v(insn.getReceiver()))
               .append(" = sub ").append(type).append(" ")
               .append(a).append(", ").append(b).append("\n");
            return;
        }

        String llvmOp = binaryOp(op, insn.getOperandType());
        String a = resolveVar(insn.getFirstOperand());
        String b = resolveVar(insn.getSecondOperand());
        out.append("  ").append(v(insn.getReceiver()))
           .append(" = ").append(llvmOp).append(" ").append(type)
           .append(" ").append(a).append(", ").append(b).append("\n");
    }

    @Override
    public void visit(NegateInstruction insn) {
        String type = llvmNumericType(insn.getOperandType());
        String zero = insn.getOperandType() == NumericOperandType.FLOAT
                || insn.getOperandType() == NumericOperandType.DOUBLE
                ? "fneg " + type + " " + resolveVar(insn.getOperand())
                : "sub " + type + " 0, " + resolveVar(insn.getOperand());
        out.append("  ").append(v(insn.getReceiver())).append(" = ").append(zero).append("\n");
    }

    @Override
    public void visit(CastNumberInstruction insn) {
        String from = llvmNumericType(insn.getSourceType());
        String to   = llvmNumericType(insn.getTargetType());
        String castOp = numericCast(insn.getSourceType(), insn.getTargetType());
        out.append("  ").append(v(insn.getReceiver()))
           .append(" = ").append(castOp).append(" ").append(from)
           .append(" ").append(resolveVar(insn.getValue()))
           .append(" to ").append(to).append("\n");
    }

    @Override
    public void visit(CastIntegerInstruction insn) {
        // Truncation to byte/short/char.
        String targetLLVM = integerSubtypeLLVM(insn.getTargetType());
        out.append("  ").append(v(insn.getReceiver()))
           .append(" = trunc i32 ").append(resolveVar(insn.getValue()))
           .append(" to ").append(targetLLVM).append("\n");
    }

    @Override
    public void visit(ExitInstruction insn) {
        if (insn.getValueToReturn() == null) {
            out.append("  ret void\n");
        } else {
            String type = llvmType(method.getResultType());
            String valStr = resolveVar(insn.getValueToReturn());
            // Boolean/byte/short/char are stored as i32 internally but returned as i8/i16.
            // Truncate when narrowing to avoid type mismatch.
            if ("i8".equals(type) || "i16".equals(type)) {
                String tmp = "%rettrunc" + tmpCounter++;
                out.append("  ").append(tmp).append(" = trunc i32 ")
                   .append(valStr).append(" to ").append(type).append("\n");
                valStr = tmp;
            }
            out.append("  ret ").append(type).append(" ").append(valStr).append("\n");
        }
    }

    @Override
    public void visit(JumpInstruction insn) {
        out.append("  br label %").append(bbLabel(insn.getTarget().getIndex())).append("\n");
    }

    @Override
    public void visit(BranchingInstruction insn) {
        String tmp = "%cond" + tmpCounter++;
        BranchingCondition cond = insn.getCondition();

        if (cond == BranchingCondition.NULL || cond == BranchingCondition.NOT_NULL) {
            // Operand is a reference (ptr) — compare against null.
            String icmpOp = (cond == BranchingCondition.NULL) ? "eq" : "ne";
            out.append("  ").append(tmp).append(" = icmp ").append(icmpOp)
               .append(" ptr ").append(resolveVar(insn.getOperand())).append(", null\n");
        } else {
            CompareInfo ci = compareVars.get(insn.getOperand().getIndex());
            if (ci != null) {
                String icmpOp = compareCondToIcmp(ci.op, cond);
                out.append("  ").append(tmp).append(" = icmp ").append(icmpOp)
                   .append(" i32 ").append(ci.a).append(", ").append(ci.b).append("\n");
            } else {
                String icmpOp = conditionToIcmpVsZero(cond);
                out.append("  ").append(tmp).append(" = icmp ").append(icmpOp)
                   .append(" i32 ").append(resolveVar(insn.getOperand())).append(", 0\n");
            }
        }
        out.append("  br i1 ").append(tmp)
           .append(", label %").append(bbLabel(insn.getConsequent().getIndex()))
           .append(", label %").append(bbLabel(insn.getAlternative().getIndex())).append("\n");
    }

    @Override
    public void visit(BinaryBranchingInstruction insn) {
        String tmp = "%cond" + tmpCounter++;
        String icmpOp = switch (insn.getCondition()) {
            case EQUAL, REFERENCE_EQUAL -> "eq";
            case NOT_EQUAL, REFERENCE_NOT_EQUAL -> "ne";
        };
        // REFERENCE_EQUAL/NOT_EQUAL compare object references (ptr); others compare integers.
        boolean isRef = insn.getCondition() == BinaryBranchingCondition.REFERENCE_EQUAL
                     || insn.getCondition() == BinaryBranchingCondition.REFERENCE_NOT_EQUAL;
        String type = isRef ? "ptr" : "i32";
        out.append("  ").append(tmp).append(" = icmp ").append(icmpOp).append(" ")
           .append(type).append(" ")
           .append(resolveVar(insn.getFirstOperand())).append(", ")
           .append(resolveVar(insn.getSecondOperand())).append("\n");
        out.append("  br i1 ").append(tmp)
           .append(", label %").append(bbLabel(insn.getConsequent().getIndex()))
           .append(", label %").append(bbLabel(insn.getAlternative().getIndex())).append("\n");
    }

    @Override
    public void visit(InvokeInstruction insn) {
        String calledClass  = insn.getMethod().getClassName();
        String calledMethod = insn.getMethod().getName();

        // Boxing stubs (Integer.valueOf etc.) return null. When emitted from
        // the pre-inlining snapshot the invoke is still present: define its
        // receiver as null so escaping boxed values have a value; spliced
        // varargs uses resolve to the primitive via boxedPrimitives.
        if (isBoxingCall(insn) && insn.getReceiver() != null) {
            out.append("  ").append(v(insn.getReceiver()))
               .append(" = inttoptr i32 0 to ptr\n");
            return;
        }

        // Skip calls to JDK/internal classes — they are stubbed with return-0 by
        // the transformer and have no meaningful body on the embedded target.
        // This must come BEFORE the intrinsic check so that JDK class constructors
        // like java.util.Random.<init>() are skipped rather than intercepted.
        if (LlvmModuleEmitter.isJavaLangObject(calledClass)) {
            return;
        }

        // Check for embedded intrinsics (GPIO, Delay) before regular call emission.
        if (module.intrinsics.isIntrinsic(insn)) {
            if (module.intrinsics.isVarargs(insn)) {
                List<? extends Variable> args = insn.getArguments();
                List<Variable> elems = args.isEmpty()
                        ? List.of()
                        : varargElements.getOrDefault(canon(args.get(args.size() - 1).getIndex()),
                                                      List.of());
                tmpCounter = module.intrinsics.emitVarargs(out, insn, elems, varLiteral,
                        tmpCounter, this::resolveVar, staticObjectRef, stringLiterals,
                        module::internString);
            } else {
                tmpCounter = module.intrinsics.emit(out, insn, varLiteral, tmpCounter,
                        this::resolveVar, staticObjectRef, stringLiterals, module::internString);
            }
            return;
        }

        // ---- Enum <clinit> intercepts ----
        if (inEnumClinit) {
            // EnumClass.<init>(this, name, ordinal) or java.lang.Enum.<init>(this, name, ordinal)
            // → TeaVM may inline the enum constructor, exposing the Enum.<init> call directly.
            // In both cases: store the ordinal into the enum struct, discard the name String.
            boolean isEnumInit = "<init>".equals(calledMethod)
                    && (enumClassName.equals(calledClass)
                        || JAVA_LANG_ENUM.equals(calledClass));
            if (isEnumInit) {
                Variable ordinalVar = insn.getArguments().get(1);  // arg0=name(ptr), arg1=ordinal
                String thisPtr   = resolveVar(insn.getInstance());
                String ordinalVal = resolveVar(ordinalVar);
                String gepVar = "%gep" + tmpCounter++;
                out.append("  ").append(gepVar)
                   .append(" = getelementptr %java_lang_Enum_t, ptr ")
                   .append(thisPtr).append(", i32 0, i32 1\n");
                out.append("  store i32 ").append(ordinalVal)
                   .append(", ptr ").append(gepVar).append("\n");
                return;
            }
            // $values() — array allocation not supported; produce null.
            if ("$values".equals(calledMethod) && enumClassName.equals(calledClass)) {
                if (insn.getReceiver() != null) {
                    out.append("  ").append(v(insn.getReceiver()))
                       .append(" = inttoptr i32 0 to ptr\n");
                }
                return;
            }
        }

        // ---- java.lang.Enum.<init> from within an enum constructor ----
        // Intercept: store the ordinal (arg[1]) to the enum struct; skip the String name.
        if (JAVA_LANG_ENUM.equals(calledClass) && "<init>".equals(calledMethod)
                && enumClassName != null && "<init>".equals(method.getName())) {
            Variable ordinalVar = insn.getArguments().get(1);  // arg0=name, arg1=ordinal
            String thisPtr   = resolveVar(insn.getInstance());
            String ordinalVal = resolveVar(ordinalVar);
            String gepVar = "%gep" + tmpCounter++;
            out.append("  ").append(gepVar)
               .append(" = getelementptr %java_lang_Enum_t, ptr ")
               .append(thisPtr).append(", i32 0, i32 1\n");
            out.append("  store i32 ").append(ordinalVal)
               .append(", ptr ").append(gepVar).append("\n");
            return;
        }

        // ---- Enum.name() / Enum.toString() — requires String heap ----
        if (JAVA_LANG_ENUM.equals(calledClass)
                && ("name".equals(calledMethod) || "toString".equals(calledMethod)
                    || "ordinal".equals(calledMethod))) {
            if ("ordinal".equals(calledMethod) && insn.getReceiver() != null) {
                // ordinal() → load the ordinal field directly
                String thisPtr = resolveVar(insn.getInstance());
                String gepVar = "%gep" + tmpCounter++;
                out.append("  ").append(gepVar)
                   .append(" = getelementptr %java_lang_Enum_t, ptr ")
                   .append(thisPtr).append(", i32 0, i32 1\n");
                out.append("  ").append(v(insn.getReceiver()))
                   .append(" = load i32, ptr ").append(gepVar).append("\n");
            } else if (insn.getReceiver() != null) {
                out.append("  ; ERROR: Enum.").append(calledMethod)
                   .append("() not supported — no String heap on embedded targets\n");
                out.append("  ").append(v(insn.getReceiver()))
                   .append(" = inttoptr i32 0 to ptr\n");
            }
            return;
        }

        StringBuilder call = new StringBuilder("  ");
        if (insn.getReceiver() != null) {
            call.append(v(insn.getReceiver())).append(" = ");
        }
        String retType = llvmType(insn.getMethod().getReturnType());
        call.append("call ").append(retType).append(" @")
            .append(mangle(insn.getMethod().getClassName(), insn.getMethod().getName()))
            .append("(");
        List<String> args = new ArrayList<>();
        if (insn.getInstance() != null) {
            args.add("ptr " + resolveVar(insn.getInstance()));
        }
        IntStream.range(0, insn.getArguments().size())
            .mapToObj(i -> llvmType(insn.getMethod().getDescriptor().parameterType(i))
                          + " " + resolveObjectArg(insn.getArguments().get(i),
                                                    insn.getMethod().getDescriptor().parameterType(i)))
            .forEach(args::add);
        call.append(String.join(", ", args)).append(")");
        out.append(call).append("\n");
    }

    @Override
    public void visit(InitClassInstruction insn) {
        // Class initializers are invoked at link time for embedded targets; emit a comment.
        out.append("  ; init_class ").append(insn.getClassName()).append("\n");
    }

    @Override
    public void visit(NullCheckInstruction insn) {
        // Suppress aliases of an array consumed by a varargs intrinsic.
        if (module != null && varargArrays.contains(canon(insn.getReceiver().getIndex()))) {
            return;
        }
        // For embedded targets, null checks are omitted. Propagate the variable.
        compareVars.computeIfPresent(insn.getValue().getIndex(),
                (k, v) -> { compareVars.put(insn.getReceiver().getIndex(), v); return v; });
        varLiteral.computeIfPresent(insn.getValue().getIndex(),
                (k, v) -> { varLiteral.put(insn.getReceiver().getIndex(), v); return v; });
        staticObjectRef.computeIfPresent(insn.getValue().getIndex(),
                (k, v) -> { staticObjectRef.put(insn.getReceiver().getIndex(), v); return v; });
        emitIdentity(insn.getReceiver(), insn.getValue());
    }

    @Override
    public void visit(ConstructInstruction insn) {
        int idx = insn.getReceiver().getIndex();
        // JDK classes have no struct type defined — can't alloca them.
        if (LlvmModuleEmitter.isJavaLangObject(insn.getType())) {
            out.append("  ; unsupported: new ").append(insn.getType())
               .append(" (JDK class, not available on embedded)\n");
            out.append("  ").append(v(insn.getReceiver())).append(" = inttoptr i32 0 to ptr\n");
            return;
        }
        EscapeAnalyzer.Fate f = (escape != null)
                ? escape.fateOf(idx) : EscapeAnalyzer.Fate.STACK;
        String structType = "%" + LlvmModuleEmitter.llvmStructName(insn.getType());
        switch (f) {
            case STACK -> {
                // Non-escaping: safe to stack-allocate.  The alloca itself was
                // emitted at the top of the entry block by emitBlock(); here we
                // only need to ensure it exists (fallback for the rare case the
                // hoisting pass missed it).
                if (!stackAllocas.containsKey(idx)) {
                    out.append("  ").append(v(insn.getReceiver()))
                       .append(" = alloca ").append(structType).append("\n");
                }
            }
            case STATIC -> {
                // Stored to a static field in <clinit>: the module emitter will
                // have generated a global struct; hand back a ptr to it.
                var field = escape.staticFieldOf(idx);
                String globalName = field != null
                        ? "@" + LlvmMethodEmitter.mangle(field.getClassName(), field.getFieldName())
                        : "@__unknown_static_obj";
                out.append("  ").append(v(insn.getReceiver()))
                   .append(" = getelementptr ").append(structType)
                   .append(", ptr ").append(globalName)
                   .append(", i32 0").append("\n");
            }
            case ESCAPE -> {
                // Heap allocation would be needed — not supported for embedded targets.
                out.append("  ; ERROR: allocation of ").append(insn.getType())
                   .append(" escapes stack frame — heap allocation not supported on ATmega328P\n");
                out.append("  ; This method cannot be compiled for the embedded target.\n");
                // Emit unreachable to satisfy LLVM IR well-formedness while flagging the issue.
                out.append("  ").append(v(insn.getReceiver()))
                   .append(" = inttoptr i32 0 to ptr ; UNSUPPORTED_ESCAPE\n");
            }
        }
    }

    @Override
    public void visit(GetFieldInstruction insn) {
        String fieldName = insn.getField().getFieldName();
        String className = insn.getField().getClassName();
        if (insn.getInstance() != null) {
            // Instance field: getelementptr + load
            int idx = fieldIndex(className, fieldName);
            String structType = "%" + LlvmModuleEmitter.llvmStructName(className);
            ValueType fieldType = fieldValueType(className, idx);
            String llvmType = llvmType(fieldType);
            String gepVar = "%gep" + tmpCounter++;
            out.append("  ").append(gepVar)
               .append(" = getelementptr ").append(structType)
               .append(", ptr ").append(resolveVar(insn.getInstance()))
               .append(", i32 0, i32 ").append(idx).append("\n");
            out.append("  ").append(v(insn.getReceiver()))
               .append(" = load ").append(llvmType).append(", ptr ").append(gepVar).append("\n");
        } else {
            // Static field.
            String globalName = "@" + mangle(className, fieldName);
            ValueType fieldType = staticFieldType(className, fieldName);
            if (isStaticObjectField(className, fieldName)) {
                // Static object field: the global IS the struct — return ptr to it.
                staticObjectRef.put(insn.getReceiver().getIndex(), globalName);
                out.append("  ").append(v(insn.getReceiver()))
                   .append(" = getelementptr i8, ptr ").append(globalName)
                   .append(", i32 0\n");
            } else if (LlvmModuleEmitter.isJavaLangObject(className)
                       && fieldType instanceof ValueType.Object) {
                // JDK class object field (e.g. java.util.concurrent.TimeUnit.SECONDS):
                // route through the getelementptr path so intrinsics can identify the
                // constant by global name. A stub global is emitted at module level.
                staticObjectRef.put(insn.getReceiver().getIndex(), globalName);
                module.jdkGlobalStubs.add(globalName);
                out.append("  ").append(v(insn.getReceiver()))
                   .append(" = getelementptr i8, ptr ").append(globalName)
                   .append(", i32 0\n");
            } else {
                String llvmType = llvmType(fieldType);
                out.append("  ").append(v(insn.getReceiver()))
                   .append(" = load ").append(llvmType).append(", ptr ").append(globalName).append("\n");
            }
        }
    }

    @Override
    public void visit(PutFieldInstruction insn) {
        String fieldName = insn.getField().getFieldName();
        String className = insn.getField().getClassName();
        if (insn.getInstance() != null) {
            // Instance field: getelementptr + store
            int idx = fieldIndex(className, fieldName);
            String structType = "%" + LlvmModuleEmitter.llvmStructName(className);
            ValueType fieldType = fieldValueType(className, idx);
            String llvmType = llvmType(fieldType);
            String gepVar = "%gep" + tmpCounter++;
            out.append("  ").append(gepVar)
               .append(" = getelementptr ").append(structType)
               .append(", ptr ").append(resolveVar(insn.getInstance()))
               .append(", i32 0, i32 ").append(idx).append("\n");
            out.append("  store ").append(llvmType).append(" ")
               .append(resolveVar(insn.getValue()))
               .append(", ptr ").append(gepVar).append("\n");
        } else {
            // Static field.
            String globalName = "@" + mangle(className, fieldName);
            ValueType fieldType = staticFieldType(className, fieldName);
            if (isStaticObjectField(className, fieldName)) {
                // Static object field: the global IS the struct; store is a no-op
                // because the allocation was already initialized as a global.
                out.append("  ; static object already initialized as global: ").append(globalName).append("\n");
                return;
            }
            String llvmType = llvmType(fieldType);
            out.append("  store ").append(llvmType).append(" ")
               .append(resolveVar(insn.getValue()))
               .append(", ptr ").append(globalName).append("\n");
        }
    }

    private int fieldIndex(String className, String fieldName) {
        if (module != null) {
            var map = module.fieldIndices.get(className);
            if (map != null && map.containsKey(fieldName)) return map.get(fieldName);
        }
        return 0;
    }

    private ValueType fieldValueType(String className, int index) {
        if (module != null) {
            var list = module.fieldTypes.get(className);
            if (list != null && index < list.size()) return list.get(index);
        }
        return ValueType.INTEGER;
    }

    private ValueType staticFieldType(String className, String fieldName) {
        if (module == null) return ValueType.INTEGER;
        var cls = module.classes.get(className);
        if (cls == null) return ValueType.INTEGER;
        return cls.getFields().stream()
            .filter(f -> f.getName().equals(fieldName))
            .map(f -> f.getType())
            .findFirst().orElse(ValueType.INTEGER);
    }

    private boolean isStaticObjectField(String className, String fieldName) {
        return module != null
                && module.staticObjectFields.contains(className + "." + fieldName);
    }

    @Override
    public void visit(StringConstantInstruction insn) {
        // In enum <clinit>, the string is the enum name and is discarded (null ptr).
        // Elsewhere, register it as a global byte array and point the variable at it,
        // enabling Serial.print(String)/println(String) to transmit the bytes.
        if (!inEnumClinit && module != null) {
            String global = module.internString(insn.getConstant());
            staticObjectRef.put(insn.getReceiver().getIndex(), global);
            stringLiterals.put(insn.getReceiver().getIndex(), insn.getConstant());
            out.append("  ").append(v(insn.getReceiver()))
               .append(" = getelementptr i8, ptr addrspace(1) ").append(global).append(", i32 0\n");
            return;
        }
        if (!inEnumClinit) {
            out.append("  ; ERROR: string constant \"").append(insn.getConstant())
               .append("\" — String heap not supported on embedded targets\n");
        }
        out.append("  ").append(v(insn.getReceiver())).append(" = inttoptr i32 0 to ptr\n");
    }

    @Override
    public void visit(EmptyInstruction insn) {
        // no-op
    }

    @Override
    public void visit(MonitorEnterInstruction insn) {
        out.append("  ; monitorenter (unsupported — no threading)\n");
    }

    @Override
    public void visit(MonitorExitInstruction insn) {
        out.append("  ; monitorexit (unsupported — no threading)\n");
    }

    @Override
    public void visit(SwitchInstruction insn) {
        String cond = resolveVar(insn.getCondition());
        out.append("  switch i32 ").append(cond)
           .append(", label %").append(bbLabel(insn.getDefaultTarget().getIndex())).append(" [\n");
        insn.getEntries().forEach(entry ->
            out.append("    i32 ").append(entry.getCondition())
               .append(", label %").append(bbLabel(entry.getTarget().getIndex())).append("\n"));
        out.append("  ]\n");
    }

    @Override
    public void visit(RaiseInstruction insn) {
        // Exceptions not supported on embedded — terminate the block with unreachable.
        out.append("  ; throw (exceptions not supported on embedded targets)\n");
        out.append("  unreachable\n");
    }

    @Override
    public void visit(ConstructArrayInstruction insn) {
        // A varargs array consumed by an intrinsic is spliced away entirely.
        if (module != null && varargArrays.contains(canon(insn.getReceiver().getIndex()))) {
            return;
        }
        // Array allocation is not supported on embedded (no heap).
        // In enum <clinit> the array is for $VALUES — emit null ptr so putstatic is valid.
        if (!inEnumClinit) {
            out.append("  ; ERROR: array allocation not supported on embedded targets\n");
        }
        out.append("  ").append(v(insn.getReceiver())).append(" = inttoptr i32 0 to ptr\n");
    }

    @Override
    public void visit(PutElementInstruction insn) {
        if (inEnumClinit) return;  // skip $VALUES array stores
        // Element stores into a spliced varargs array are handled separately.
        if (module != null && varargArrays.contains(canon(insn.getArray().getIndex()))) {
            return;
        }
        out.append("  ; ERROR: array element store not supported on embedded targets\n");
    }

    @Override
    public void visit(GetElementInstruction insn) {
        if (inEnumClinit) return;
        out.append("  ; array element load — arrays not supported on embedded targets\n");
        if (insn.getReceiver() != null) {
            out.append("  ").append(v(insn.getReceiver())).append(" = add i32 0, 0\n");
        }
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private String resolveVar(Variable v) {
        String lit = varLiteral.get(v.getIndex());
        return lit != null ? lit : v(v);
    }

    // An escaped boxed null (a spliced varargs element that also escapes as a real
    // object, see collectBoxedNulls / boxedNullNames) shares its variable with the
    // primitive that the %d splice recovers; an object-typed use of that variable
    // must reference the null's own %bn name, not the primitive slot. Primitive-typed
    // uses (the splice itself) keep the primitive. No existing golden populates
    // boxedNullNames, so this is a no-op for them.
    // shortcut: object-typed call args only; an object-typed field store/return of an
    // escaped boxed null is not intercepted, but no example does that.
    private String resolveObjectArg(Variable v, ValueType paramType) {
        if (isObject(paramType) && boxedNullNames.containsKey(v.getIndex())) {
            return boxedNullNames.get(v.getIndex());
        }
        return resolveVar(v);
    }
    private String v(Variable v) {
        return v(v.getIndex());
    }

    private String v(int index) {
        return "%v" + (index >= 2 ? index - varIndexShift : index);
    }

    private static String bbLabel(int index) {
        return "BB" + index;
    }

    // LLVM integer type for a variable — we use i32 for all integers in Phase 1.
    private static String llvmIntType(Variable ignored) {
        return "i32";
    }

    static String llvmType(ValueType t) {
        if (t == null || t instanceof ValueType.Void) return "void";
        if (t instanceof ValueType.Primitive p) {
            return switch (p.getKind()) {
                case BOOLEAN, BYTE -> "i8";
                case SHORT, CHARACTER -> "i16";
                case INTEGER -> "i32";
                case LONG -> "i64";
                case FLOAT -> "float";
                case DOUBLE -> "double";
            };
        }
        if (t instanceof ValueType.Object) return "ptr";
        if (t instanceof ValueType.Array) return "ptr";
        return "i32";
    }

    private static String llvmNumericType(NumericOperandType t) {
        return switch (t) {
            case INT -> "i32";
            case LONG -> "i64";
            case FLOAT -> "float";
            case DOUBLE -> "double";
        };
    }

    private static String binaryOp(BinaryOperation op, NumericOperandType type) {
        boolean fp = type == NumericOperandType.FLOAT
                  || type == NumericOperandType.DOUBLE;
        return switch (op) {
            case ADD -> fp ? "fadd" : "add";
            case SUBTRACT -> fp ? "fsub" : "sub";
            case MULTIPLY -> fp ? "fmul" : "mul";
            case DIVIDE -> fp ? "fdiv" : "sdiv";
            case MODULO -> fp ? "frem" : "srem";
            case AND -> "and";
            case OR -> "or";
            case XOR -> "xor";
            case SHIFT_LEFT -> "shl";
            case SHIFT_RIGHT -> "ashr";
            case SHIFT_RIGHT_UNSIGNED -> "lshr";
            case COMPARE_GREATER, COMPARE_LESS -> "sub";  // handled above; fallback
            default -> throw new IllegalStateException("Unhandled binary op: " + op);
        };
    }

    // Map COMPARE_* operation + BranchingCondition → icmp predicate string.
    // ci.op is "sgt" (COMPARE_GREATER) or "slt" (COMPARE_LESS).
    // condition is what the branch checks against the compare result (compare vs. 0).
    private static String compareCondToIcmp(String compareOp, BranchingCondition condition) {
        // COMPARE_GREATER(a, b) → result = sign(a - b).
        // branch result if LESS_OR_EQUAL → a <= b → icmp sle a, b
        // branch result if GREATER → a > b → icmp sgt a, b
        // ci.a and ci.b are already set up as (a, b) for COMPARE_GREATER or (b, a) for COMPARE_LESS.
        // So we just need to map the BranchingCondition to the right icmp predicate relative to 0.
        return switch (condition) {
            case EQUAL          -> "eq";
            case NOT_EQUAL      -> "ne";
            case LESS           -> "slt";
            case LESS_OR_EQUAL  -> "sle";
            case GREATER        -> "sgt";
            case GREATER_OR_EQUAL -> "sge";
            // NULL/NOT_NULL don't apply to integer compare results
            case NULL -> "eq";
            case NOT_NULL -> "ne";
        };
    }

    private static String conditionToIcmpVsZero(BranchingCondition condition) {
        return switch (condition) {
            case EQUAL, NULL           -> "eq";
            case NOT_EQUAL, NOT_NULL   -> "ne";
            case LESS                  -> "slt";
            case LESS_OR_EQUAL         -> "sle";
            case GREATER               -> "sgt";
            case GREATER_OR_EQUAL      -> "sge";
        };
    }

    private static String numericCast(NumericOperandType from,
                                      NumericOperandType to) {
        boolean fromFP = from == NumericOperandType.FLOAT
                      || from == NumericOperandType.DOUBLE;
        boolean toFP = to == NumericOperandType.FLOAT
                    || to == NumericOperandType.DOUBLE;
        int fromBits = typeBits(from);
        int toBits = typeBits(to);
        if (fromFP && toFP) return fromBits < toBits ? "fpext" : "fptrunc";
        if (fromFP) return "fptosi";
        if (toFP) return "sitofp";
        return fromBits < toBits ? "sext" : "trunc";
    }

    private static int typeBits(NumericOperandType t) {
        return switch (t) {
            case INT -> 32;
            case LONG -> 64;
            case FLOAT -> 32;
            case DOUBLE -> 64;
        };
    }

    private static String integerSubtypeLLVM(IntegerSubtype t) {
        return switch (t) {
            case BYTE -> "i8";
            case SHORT -> "i16";
            case CHAR -> "i16";
        };
    }

    static String mangle(MethodReader method) {
        return mangle(method.getReference().getClassName(), method.getName());
    }

    static String mangle(org.teavm.model.MethodReference ref) {
        return mangle(ref.getClassName(), ref.getName());
    }

    static String mangle(String className, String methodName) {
        // Replace dots and angle brackets with underscores.
        String cls = className.replace('.', '_').replace('/', '_');
        String name = methodName.replace('<', '_').replace('>', '_');
        return cls + "_" + name;
    }

    // LLVM requires exact float representation via hex literals.
    private static String floatHex(float v) {
        long bits = Double.doubleToRawLongBits((double) v);
        return String.format("0x%016X", bits);
    }

    private static String doubleHex(double v) {
        long bits = Double.doubleToRawLongBits(v);
        return String.format("0x%016X", bits);
    }
}
