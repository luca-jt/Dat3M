package com.dat3m.dartagnan.program.processing;

import com.dat3m.dartagnan.expression.Expression;
import com.dat3m.dartagnan.expression.ExpressionFactory;
import com.dat3m.dartagnan.expression.ExpressionVisitor;
import com.dat3m.dartagnan.expression.booleans.BoolBinaryExpr;
import com.dat3m.dartagnan.expression.booleans.BoolBinaryOp;
import com.dat3m.dartagnan.expression.booleans.BoolUnaryExpr;
import com.dat3m.dartagnan.expression.integers.*;
import com.dat3m.dartagnan.expression.misc.ITEExpr;
import com.dat3m.dartagnan.expression.type.IntegerType;
import com.dat3m.dartagnan.expression.utils.IntegerHelper;
import com.dat3m.dartagnan.program.Function;
import com.dat3m.dartagnan.program.IRHelper;
import com.dat3m.dartagnan.program.Register;
import com.dat3m.dartagnan.program.analysis.DominatorAnalysis;
import com.dat3m.dartagnan.program.analysis.LoopAnalysis;
import com.dat3m.dartagnan.program.analysis.ReachingDefinitionsAnalysis;
import com.dat3m.dartagnan.program.event.Event;
import com.dat3m.dartagnan.program.event.EventFactory;
import com.dat3m.dartagnan.program.event.RegReader;
import com.dat3m.dartagnan.program.event.RegWriter;
import com.dat3m.dartagnan.program.event.core.Assume;
import com.dat3m.dartagnan.program.event.core.CondJump;
import com.dat3m.dartagnan.program.event.core.Label;
import com.dat3m.dartagnan.program.event.core.Local;
import com.dat3m.dartagnan.program.event.core.annotations.LoopBound;
import com.dat3m.dartagnan.program.event.functions.Return;
import com.dat3m.dartagnan.utils.DominatorTree;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.sosy_lab.common.configuration.Configuration;
import org.sosy_lab.common.configuration.IntegerOption;
import org.sosy_lab.common.configuration.InvalidConfigurationException;
import org.sosy_lab.common.configuration.Option;
import org.sosy_lab.common.configuration.Options;

import java.math.BigInteger;
import java.util.*;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static com.dat3m.dartagnan.configuration.OptionNames.BOUND_CAP;
import static java.math.BigInteger.ONE;
import static java.math.BigInteger.ZERO;

/*
    This pass computes, for each (not yet unrolled and not yet annotated) loop, a LoopCounter that describes how often the
    loop takes its backjump depending on the register values at loop entry, and annotates the loop with a hard or soft bound.

    A single iteration is symbolically executed to express the value of each register as an affine function "c0 + c1*r1 + ... + cn*rn"
    over the register values at the loop header. If two paths assign different constants (e.g. "i + 1" and "i + 2"), the
    constant becomes a range. A register whose value at the end of an iteration is "r + [s, t]" is a recurrence with a
    step in [s, t]. For each term of an exit condition that compares such an evolution with a loop-invariant value, the
    count follows from the distance between start and limit, and the step. Exits checked in every iteration bound the count
    from above; if we know all ways out of the loop, the earliest exit bounds it from below.

    Inputs to the loop are constants if they have a unique constant definition. Otherwise, their range is the type range,
    restricted by all constraints "r op c" that dominate the loop: dominating assumptions/conditional jumps before the loop.

    If the backjump count is bounded by a constant (and does not exceed the cap), the loop gets a hard bound. Otherwise,
    it gets a soft bound: we unroll at least as often as the loop surely iterates (up to the cap). LoopUnrolling places a
    LoopEntryProbe that reads the inputs, so that a witness that reaches the unrolling bound tells which bound the loop requires.

    Example: "for (i = 0; i < n; i += 2) { Body }" after "assume(n <= 10)" has the shape:

            assume(n <= 10)
            i <- 0
        Loop:
            r1 <- ITE((i < n), 1, 0)
            if (r1 != 0) then goto Continue
            goto Exit
        Continue:
            Body
            r2 <- (i + 2)
            i <- r2
            goto Loop
        Exit:
            ...

    where we get the recurrence i = {0, +, 2}, n in range [INT_MIN, 10], the backjump count in [0, 5] and a hard bound 6.
*/
@Options
public class ScalarEvolution implements FunctionProcessor {

    private static final Logger logger = LoggerFactory.getLogger(ScalarEvolution.class);

    private static final ExpressionFactory expressions = ExpressionFactory.getInstance();

    @Option(name = BOUND_CAP,
            description = "Caps the loop bounds that get computed automatically: " +
                    "loops with a larger bound get unrolled at least this many times (or more if the bound is larger)." +
                    " The value 0 (default) disables the cap.",
            secure = true)
    @IntegerOption(min = 0)
    private int boundCap = 0;

    private final ReachingDefinitionsAnalysis.Config reachingDefinitionsAnalysis;

    private ScalarEvolution(Configuration config) throws InvalidConfigurationException {
        config.inject(this);
        reachingDefinitionsAnalysis = ReachingDefinitionsAnalysis.configure(config);
    }

    public static ScalarEvolution fromConfig(Configuration config) throws InvalidConfigurationException {
        return new ScalarEvolution(config);
    }


    private record LoopInfo(LoopCounter counter, Map<Register, LoopBound> probes) { }

    /// The register values on a path through the iteration and the branch conditions taken on it (`null` if one is unknown).
    private record SimState(Map<Register, Value> registerValues, List<Condition> pathConditions) {

        private SimState(SimState other) {
            this(new HashMap<>(other.registerValues), other.pathConditions);
        }

        private SimState assuming(Condition condition) {
            final List<Condition> extended = new ArrayList<>(pathConditions);
            extended.add(condition);
            return new SimState(registerValues, extended);
        }
    }


    @Override
    public void run(Function function) {
        if (!function.hasBody()) return;
        final List<LoopAnalysis.LoopInfo> loops = LoopAnalysis.onFunction(function).getLoopsOfFunction(function);
        if (loops.isEmpty()) return;

        final var preDominatorTree = DominatorAnalysis.computePreDominatorTree(function.getEntry(), function.getExit());
        final Map<Label, LoopInfo> loopInfoMap = new LinkedHashMap<>();

        //
        // Compute the counters of all loops that are not annotated yet.
        //
        for (var loop : loops) {
            final List<Event> body = loop.iterations().getFirst().computeBody();
            logger.trace("ScalarEvolution input:\n    {}", body.stream().map(Object::toString).collect(Collectors.joining("\n    ")));
            final Label loopHeader = (Label) body.getFirst();
            if (loopHeader.getPredecessor() instanceof LoopBound) continue; // We do not overwrite existing annotations.

            final Event backJump = body.getLast();
            final Set<Event> bodySet = new HashSet<>(body);
            final Evaluator evaluator = new Evaluator();

            //
            // Symbolically execute a single loop iteration.
            //
            final Map<Label, SimState> incomingBranchStates = new HashMap<>();
            final Map<CondJump, Condition> continueConditions = new LinkedHashMap<>();
            final Set<Event> knownExits = new HashSet<>(); // exiting jumps whose condition we know
            boolean canLeaveViaReturn = false;

            // We update the local state on every modifying instruction and cache it when we could jump to another location.
            // If we reach that location, all states that could have come before are merged.
            // The state only contains known register values. In the beginning every register contains its affine value at the header.
            // The continueConditions store the conditions that have to hold in order for a next loop iteration to run.

            var state = new SimState(
                    body.stream()
                        .filter(RegReader.class::isInstance).map(RegReader.class::cast)
                        .flatMap(reader -> reader.getRegisterReads().stream())
                        .map(Register.Read::register)
                        .filter(reg -> reg.getType() instanceof IntegerType)
                        .distinct()
                        .collect(Collectors.toMap(
                                reg -> reg,
                                Affine::of
                        )),
                    List.of()
            );

            for (Event event : body) {
                if (event instanceof Label label && label != loopHeader) {
                    state = mergeStates(state, incomingBranchStates.remove(label));
                    if (state != null) {
                        // If this is an inner loop of a nesting, we lose all information about the registers it modifies.
                        final var modified_registers = label.getJumpSet().stream()
                                .filter(IRHelper::isBackJump)
                                .flatMap(bj -> IRHelper.getEventsFromTo(label, bj, true).stream())
                                .filter(RegWriter.class::isInstance).map(RegWriter.class::cast)
                                .map(RegWriter::getResultRegister)
                                .collect(Collectors.toSet());

                        state.registerValues().keySet().removeAll(modified_registers);
                    }
                }
                if (state == null) continue;

                if (event instanceof Local local) {
                    final var evalResult = evaluator.evaluate(local.getExpr(), state.registerValues());
                    if (evalResult != null) {
                        state.registerValues().put(local.getResultRegister(), evalResult);
                    } else {
                        state.registerValues().remove(local.getResultRegister());
                    }
                } else if (event instanceof CondJump jump) {
                    final boolean isExit = !bodySet.contains(jump.getLabel());
                    final Condition guard = jump.isGoto() ? null : (evaluator.evaluate(jump.getGuard(), state.registerValues()) instanceof Condition c ? c : null);

                    if (!isExit && !IRHelper.isBackJump(jump)) {
                        incomingBranchStates.merge(jump.getLabel(), guard == null ? new SimState(state) : state.assuming(guard), ScalarEvolution::mergeStates);
                    }

                    // We check if the jump exits on true or false of its condition, meaning it has the shape:
                    // (1) if (exitCond) goto Exit;
                    // (2) if (continueCond) goto L; goto Exit;
                    // We register the condition of every exit. Whether it is checked in every iteration (it dominates the backjump) only matters for the upper bound and is decided later.

                    final boolean exitsOnFallthrough = jump.getSuccessor() instanceof CondJump next && next.isGoto()
                            && !bodySet.contains(next.getLabel());

                    if (guard != null && (isExit || exitsOnFallthrough)) {
                        continueConditions.put(jump, isExit ? guard.negate() : guard);
                        knownExits.add(isExit ? jump : jump.getSuccessor()); // the exiting jump: this one, or the goto after it
                    }

                    // Here the fallthrough continues on the path where the guard does not hold.
                    if (guard != null) state = state.assuming(guard.negate());
                }
                if (event instanceof Return) {
                    canLeaveViaReturn = true;
                }

                if (event == backJump) {
                    break; // do not kill the final state
                } else if (IRHelper.isAlwaysBranching(event)) {
                    state = null; // do not carry further the current state, it will be merged at the label
                }
            }
            if (state == null) continue;

            //
            // Find the evolutions of the terms of each exit condition, based on the recurrences {r, +, [minStep, maxStep]}.
            //
            final List<ExitCheck> exits = new ArrayList<>();
            for (var entry : continueConditions.entrySet()) {
                final Condition condition = entry.getValue();

                final List<ExitEvolution> evolutions = new ArrayList<>();
                for (Comparison term : condition.terms()) {
                    final ExitEvolution evolution = computeEvolution(term, state);
                    if (evolution == null) continue;
                    evolutions.add(evolution);
                }

                final boolean everyIteration = preDominatorTree.isDominatedBy(backJump, entry.getKey());
                exits.add(new ExitCheck(evolutions, condition.isAnd(), evolutions.size() == condition.terms().size(), everyIteration));
            }
            if (exits.stream().allMatch(exit -> exit.terms().isEmpty())) continue; // no exit has an affine evolution

            // We know all ways to leave the loop if we know the condition of every exiting jump, and there is no other way out.
            final boolean knowsAllExits = !canLeaveViaReturn && body.stream().allMatch(e -> !(e instanceof CondJump jump && !bodySet.contains(jump.getLabel())) || knownExits.contains(e));
            final LoopCounter counter = new LoopCounter(exits, knowsAllExits);

            // To find the definitions that reach the loop from the outside, we temporarily insert events in front of the loop that read the registers of interest.
            final Map<Register, LoopBound> probes = new LinkedHashMap<>();
            counter.getInputRegisters().forEach(reg -> probes.computeIfAbsent(reg, EventFactory::newLoopBound));
            loopHeader.insertBefore(probes.values());

            loopInfoMap.put(loopHeader, new LoopInfo(counter, probes));
        }

        //
        // Compute the reaching definitons with the inserted probes.
        //
        if (loopInfoMap.isEmpty()) return;
        final ReachingDefinitionsAnalysis reachingDefinitions = reachingDefinitionsAnalysis.forFunction(function);

        //
        // Compute the ranges of the counter inputs at loop entry.
        //
        loopInfoMap.forEach((loopHeader, loopInfo) -> {
            final Map<Register, ValueRange> ranges = new HashMap<>();

            loopInfo.probes().forEach((register, probe) -> {
                // Follow the chain of copies that provides the entry value. If the chain ends in a constant, we are done.
                final IntegerType type = (IntegerType) register.getType();
                final Map<Register, RegWriter> aliases = new HashMap<>();
                RegReader reader = probe;
                Register reg = register;

                while (true) {
                    final List<RegWriter> writers = reachingDefinitions.getWriters(reader).ofRegister(reg).getMayWriters();
                    if (writers.size() != 1) break;
                    final RegWriter writer = writers.getFirst();
                    if (!(writer != reader && preDominatorTree.isDominatedBy(reader == probe ? loopHeader : reader, writer))) break;

                    aliases.put(reg, writer);
                    if (writer instanceof Local local && local.getExpr() instanceof IntLiteral literal) {
                        final var range = ValueRange.point(literal.getValue(), type);
                        ranges.put(register, range);
                        return;
                    }
                    if (!(writer instanceof Local local && local.getExpr() instanceof Register copied)) break;

                    reader = local;
                    reg = copied;
                }

                // Restrict the type range by all conditions on these registers that dominate the loop:
                // assumptions, and conditional jumps where the loop is only reachable via one of the successors.
                ValueRange range = ValueRange.top(type);
                if (!aliases.isEmpty()) {
                    for (Event dominator : preDominatorTree.getStrictDominators(loopHeader)) {
                        if (dominator instanceof Assume assume) {
                            range = restrict(range, assume.getExpr(), true, assume, aliases, loopHeader, reachingDefinitions, preDominatorTree);
                        } else if (dominator instanceof CondJump jump && !jump.isGoto() && jump.getLabel() != jump.getSuccessor()) {
                            // The guard (or its negation) holds if the loop can only be reached via the target (or the fallthrough).
                            final Label target = jump.getLabel();
                            final Event next = jump.getSuccessor();

                            final boolean onlyViaTarget = preDominatorTree.isDominatedBy(loopHeader, target)
                                    && target.getJumpSet().equals(Set.of(jump))
                                    && IRHelper.isAlwaysBranching(target.getPredecessor());

                            final boolean onlyViaNext = preDominatorTree.isDominatedBy(loopHeader, next)
                                    && !(next instanceof Label label && !label.getJumpSet().isEmpty());

                            if (onlyViaTarget != onlyViaNext) {
                                range = restrict(range, jump.getGuard(), onlyViaTarget, jump, aliases, loopHeader, reachingDefinitions, preDominatorTree);
                            }
                        }
                    }
                }
                ranges.put(register, range);
            });

            // Remove the probes.
            loopInfo.probes().values().forEach(Event::forceDelete);

            //
            // Annotate the loop.
            //
            final IntRange count = loopInfo.counter().getBackJumpCount(ranges);
            final BigInteger maxBound = BigInteger.valueOf(boundCap > 0 ? boundCap : Integer.MAX_VALUE);

            // the last iteration only does the exit check, hence the +1
            final BigInteger upper = count.ub() == null ? null : count.ub().add(ONE);
            final BigInteger lower = count.lb().add(ONE);
            final boolean isHard = upper != null && upper.compareTo(maxBound) <= 0;

            // A soft bound unrolls at least as often as the loop surely iterates (up to the cap), or as often as the global bound says if that is larger.
            final BigInteger bound = isHard ? upper : lower.compareTo(maxBound) <= 0 ? lower : boundCap > 0 ? maxBound : ONE;

            logger.debug(
                    "Loop {} in function {} takes its backjump between {} and {} times: {} bound {}.",
                    loopHeader.getName(),
                    loopHeader.getFunction().getName(),
                    count.lb(),
                    count.ub() == null ? "?" : count.ub(),
                    isHard ? "hard" : "soft",
                    bound
            );

            final IntegerType archType = loopHeader.getFunction().getProgram().getArchType();
            loopHeader.insertBefore(EventFactory.newLoopBound(expressions.makeValue(bound, archType), !isHard, loopInfo.counter()));
        });
    }


    /// Merges the states of two joining control-flow paths. `null` represents the state of an unreachable path.
    private static SimState mergeStates(SimState first, SimState second) {
        if (first == null || second == null) return first == null ? second : first;

        final List<Condition> onlyFirst = first.pathConditions().stream().filter(c -> !second.pathConditions().contains(c)).toList();
        final List<Condition> onlySecond = second.pathConditions().stream().filter(c -> !first.pathConditions().contains(c)).toList();
        // If the paths differ only in the outcome of one branch, `split` is the condition that holds on the first one.
        final Condition split = (onlyFirst.size() == 1 && onlySecond.size() == 1 && onlyFirst.getFirst().negate().equals(onlySecond.getFirst())) ? onlyFirst.getFirst() : null;
        final var mergedPathConditions = new ArrayList<>(first.pathConditions());
        mergedPathConditions.retainAll(second.pathConditions());

        final Map<Register, Value> remainingValues = first.registerValues();
        remainingValues.keySet().retainAll(second.registerValues().keySet());
        remainingValues.replaceAll((reg, x) -> {
            final var y = second.registerValues().get(reg);

            if (x.equals(y)) return x;
            if (x instanceof Affine a && y instanceof Affine b) return a.join(b);
            if (split == null) return null;
            // Check for a 0/1 constant on one side and a condition on the other.
            if (y instanceof Affine b && b.isConstant() && b.constant().compareTo(ONE) <= 0 && x instanceof Condition c) {
                return b.constant().signum() == 0 ? Condition.combine(split, true, c) : Condition.combine(split.negate(), false, c);
            }
            if (x instanceof Affine a && a.isConstant() && a.constant().compareTo(ONE) <= 0 && y instanceof Condition c) {
                return a.constant().signum() == 0 ? Condition.combine(split.negate(), true, c) : Condition.combine(split, false, c);
            }
            return null;
        });
        remainingValues.values().removeIf(Objects::isNull);

        return new SimState(remainingValues, mergedPathConditions);
    }


    private static BigInteger normalize(BigInteger value, IntegerType type) {
        return value.mod(ONE.shiftLeft(type.getBitWidth()));
    }

    /// The value modulo 2^bitWidth as the representative closest to zero (e.g., 2^32 - 1 becomes -1).
    /// Unlike IntegerHelper.normalizeSigned, this accepts any value (e.g., the difference of two normalized values).
    private static BigInteger delta(BigInteger value, IntegerType type) {
        return IntegerHelper.normalizeSigned(normalize(value, type), type.getBitWidth());
    }


    /// Restricts `range` by the constraints "r op c" that follow from `condition` being `holds` at `position`, where r is one of the `aliases` of the input register.
    private static ValueRange restrict(
            ValueRange range,
            Expression condition,
            boolean holds,
            RegReader position,
            Map<Register, RegWriter> aliases,
            Label loopHeader,
            ReachingDefinitionsAnalysis reachingDefinitions,
            DominatorTree<Event> preDominatorTree
    ) {
        if (condition instanceof BoolUnaryExpr negation) {
            return restrict(range, negation.getOperand(), !holds, position, aliases, loopHeader, reachingDefinitions, preDominatorTree);
        } else if (condition instanceof BoolBinaryExpr bin && bin.getKind() != BoolBinaryOp.IFF) {
            // When the binary expression does not conform to `holds` (not both sides contribute to the same range), we use the hull of both restrictions.
            final boolean both = bin.getKind() == (holds ? BoolBinaryOp.AND : BoolBinaryOp.OR);
            final ValueRange left = restrict(range, bin.getLeft(), holds, position, aliases, loopHeader, reachingDefinitions, preDominatorTree);
            return both ? restrict(left, bin.getRight(), holds, position, aliases, loopHeader, reachingDefinitions, preDominatorTree)
                    : left.hull(restrict(range, bin.getRight(), holds, position, aliases, loopHeader, reachingDefinitions, preDominatorTree));
        } else if (condition instanceof Register reg && getUniqueDefinition(reg, position, reachingDefinitions, preDominatorTree) instanceof Local def) { // a boolean register holding a condition
            return restrict(range, def.getExpr(), holds, def, aliases, loopHeader, reachingDefinitions, preDominatorTree);
        } else if (condition instanceof IntCmpExpr cmp) {
            final boolean swap = cmp.getLeft() instanceof IntLiteral;
            if (!((swap ? cmp.getRight() : cmp.getLeft()) instanceof Register reg && (swap ? cmp.getLeft() : cmp.getRight()) instanceof IntLiteral literal)) return range;
            final IntCmpOp op = holds ? cmp.getKind() : cmp.getKind().inverted();
            final IntCmpOp normalizedOp = swap ? op.reverse() : op;

            if (holdsAtLoopEntry(reg, position, aliases.get(reg), loopHeader, reachingDefinitions)) {
                range = range.restrict(normalizedOp, literal.getValue());
            }

            // Check for tests of results from instructions of the form r <- ITE(cond, 1, 0) or r <- ITE(cond, 0, 1).
            if ((normalizedOp == IntCmpOp.EQ || normalizedOp == IntCmpOp.NEQ) && (literal.isZero() || literal.isOne())
                    && getUniqueDefinition(reg, position, reachingDefinitions, preDominatorTree) instanceof Local def
                    && def.getExpr() instanceof ITEExpr ite
                    && ite.getTrueCase() instanceof IntLiteral t && ite.getFalseCase() instanceof IntLiteral f
                    && t.getValue().add(f.getValue()).equals(ONE)
            ) {
                final boolean testsForOne = (normalizedOp == IntCmpOp.EQ) == literal.isOne();
                range = restrict(range, ite.getCondition(), testsForOne == t.isOne(), def, aliases, loopHeader, reachingDefinitions, preDominatorTree);
            }
        }
        return range;
    }

    /// A constraint on a register at `position` holds at the loop entry if it has the same unique writer at both places and there are not backjumps in between.
    private static boolean holdsAtLoopEntry(Register reg, RegReader position, RegWriter writer, Label loopHeader, ReachingDefinitionsAnalysis reachingDefinitions) {
        if (writer == null || !reachingDefinitions.getWriters(position).ofRegister(reg).getMayWriters().equals(List.of(writer))) return false;
        for (Event e = position; e != loopHeader; e = e.getSuccessor()) {
            if (e instanceof CondJump jump && IRHelper.isBackJump(jump)) return false;
        }
        return true;
    }

    private static RegWriter getUniqueDefinition(Register reg, RegReader position, ReachingDefinitionsAnalysis reachingDefinitions, DominatorTree<Event> preDominatorTree) {
        final List<RegWriter> writers = reachingDefinitions.getWriters(position).ofRegister(reg).getMayWriters();
        return writers.size() == 1 && preDominatorTree.isDominatedBy(position, writers.getFirst()) ? writers.getFirst() : null;
    }


    /// A general integer range that is used for unroll bounds and recurrence steps.
    public record IntRange(BigInteger lb, BigInteger ub) {

        public static IntRange point(BigInteger value) {
            return new IntRange(value, value);
        }

        public static IntRange atLeast(BigInteger lb) {
            return new IntRange(lb, null);
        }

        public boolean isPoint() {
            return lb.equals(ub);
        }
    }


    /// The possible values of an integer register, both in signed and unsigned interpretation.
    public record ValueRange(IntegerType type, BigInteger sMin, BigInteger sMax, BigInteger uMin, BigInteger uMax) {

        public static ValueRange top(IntegerType type) {
            return new ValueRange(type, type.getMinimumValue(true), type.getMaximumValue(true), ZERO, type.getMaximumValue(false));
        }

        public static ValueRange point(BigInteger value, IntegerType type) {
            final BigInteger s = IntegerHelper.normalizeSigned(value, type.getBitWidth());
            final BigInteger u = IntegerHelper.normalizeUnsigned(value, type.getBitWidth());
            return new ValueRange(type, s, s, u, u);
        }

        public ValueRange hull(ValueRange other) {
            return new ValueRange(type, sMin.min(other.sMin), sMax.max(other.sMax), uMin.min(other.uMin), uMax.max(other.uMax));
        }

        public boolean isPoint() {
            return sMin.equals(sMax);
        }

        /// The value of a point range in unsigned representation.
        public BigInteger getPointValue() {
            return uMin;
        }

        public BigInteger getMin(boolean signed) {
            return signed ? sMin : uMin;
        }

        public BigInteger getMax(boolean signed) {
            return signed ? sMax : uMax;
        }

        /// Restricts the range to the values v that satisfy "v op value". Contradicting constraints leave the range unchanged.
        public ValueRange restrict(IntCmpOp op, BigInteger value) {
            final int width = type.getBitWidth();

            if (op == IntCmpOp.EQ) {
                final ValueRange p = point(value, type);
                final boolean contained = sMin.compareTo(p.sMin) <= 0 && p.sMax.compareTo(sMax) <= 0 && uMin.compareTo(p.uMin) <= 0 && p.uMax.compareTo(uMax) <= 0;
                return contained ? p : this;
            }

            BigInteger sLo = sMin, sHi = sMax, uLo = uMin, uHi = uMax;
            if (op == IntCmpOp.NEQ) {
                // Excluding a single value only shrinks the range if it lies on a border (in either interpretation).
                final ValueRange p = point(value, type);

                if (p.sMin.equals(sLo))      sLo = sLo.add(ONE);
                else if (p.sMin.equals(sHi)) sHi = sHi.subtract(ONE);

                if (p.uMin.equals(uLo))      uLo = uLo.add(ONE);
                else if (p.uMin.equals(uHi)) uHi = uHi.subtract(ONE);
            } else {
                final boolean signed = op.isSigned();
                final BigInteger normalized = signed ? IntegerHelper.normalizeSigned(value, width) : IntegerHelper.normalizeUnsigned(value, width);
                BigInteger lo = signed ? sLo : uLo;
                BigInteger hi = signed ? sHi : uHi;
                switch (op) {
                    case LT, ULT   -> hi = hi.min(normalized.subtract(ONE));
                    case LTE, ULTE -> hi = hi.min(normalized);
                    case GT, UGT   -> lo = lo.max(normalized.add(ONE));
                    case GTE, UGTE -> lo = lo.max(normalized);
                    default -> { }
                }
                if (signed) { sLo = lo; sHi = hi; } else { uLo = lo; uHi = hi; }
            }

            // Transfers information between the two interpretations, where they agree on the represented values.
            if (sLo.signum() >= 0) {
                uLo = uLo.max(sLo);
                uHi = uHi.min(sHi);
            }
            if (uHi.compareTo(type.getMaximumValue(true)) <= 0) {
                sLo = sLo.max(uLo);
                sHi = sHi.min(uHi);
            }
            if (sLo.compareTo(sHi) > 0 || uLo.compareTo(uHi) > 0) return this;

            if (sLo.equals(sHi)) {
                return point(sLo, type);
            } else if (uLo.equals(uHi)) {
                return point(uLo, type);
            } else {
                return new ValueRange(type, sLo, sHi, uLo, uHi);
            }
        }
    }


    /// Symbolic value used in the execution of a loop iteration.
    private sealed interface Value permits Affine, Condition { }


    /// The integer value "constant + [0, spread] + SUM coefficients(r)*r" modulo 2^bitWidth.
    /// Constant and coefficients are normalized to their unsigned representation, there are no zero-coefficients.
    /// The spread is non-negative and arises from joining paths that differ in the constant.
    private record Affine(IntegerType type, BigInteger constant, BigInteger spread, Map<Register, BigInteger> coefficients) implements Value {

        private static Affine of(BigInteger constant, IntegerType type) {
            return new Affine(type, normalize(constant, type), ZERO, Map.of());
        }

        private static Affine of(Register register) {
            return new Affine((IntegerType) register.getType(), ZERO, ZERO, Map.of(register, ONE));
        }

        private boolean isConstant() {
            return coefficients.isEmpty() && spread.signum() == 0;
        }

        private Affine add(Affine other) {
            final Map<Register, BigInteger> sum = new LinkedHashMap<>(coefficients);
            other.coefficients.forEach((reg, coeff) -> sum.merge(reg, coeff, (x, y) -> normalize(x.add(y), type)));
            sum.values().removeIf(coeff -> coeff.signum() == 0);
            return new Affine(type, normalize(constant.add(other.constant), type), spread.add(other.spread), sum);
        }

        private Affine sub(Affine other) {
            return add(other.scale(ONE.negate()));
        }

        private Affine scale(BigInteger factor) {
            final BigInteger f = delta(factor, type);
            final Map<Register, BigInteger> scaled = new LinkedHashMap<>();
            coefficients.forEach((reg, coeff) -> scaled.put(reg, normalize(coeff.multiply(f), type)));
            scaled.values().removeIf(coeff -> coeff.signum() == 0);
            // A negative factor turns the upper end of the spread into the new lower end.
            final BigInteger low = f.signum() >= 0 ? constant : constant.add(spread);
            return new Affine(type, normalize(low.multiply(f), type), spread.multiply(f.abs()), scaled);
        }

        /// The smallest value that covers both values, or `null` if they differ in more than the constant.
        private Affine join(Affine other) {
            if (!type.equals(other.type) || !coefficients.equals(other.coefficients)) return null;

            final int width = type.getBitWidth();
            final BigInteger offset = delta(other.constant.subtract(constant), type);
            final BigInteger lo = offset.min(ZERO);
            final BigInteger hi = spread.max(offset.add(other.spread));
            final BigInteger joinedSpread = hi.subtract(lo);

            return joinedSpread.bitLength() < width - 1 ? new Affine(type, normalize(constant.add(lo), type), joinedSpread, coefficients) : null;
        }

        /// The exact value (in unsigned representation) if all registers have a single value, otherwise `null`.
        private BigInteger evaluate(Map<Register, ValueRange> ranges) {
            if (spread.signum() != 0) return null;

            BigInteger value = constant;
            for (var entry : coefficients.entrySet()) {
                final var range = ranges.get(entry.getKey());
                if (range == null || !range.isPoint()) return null;
                value = value.add(entry.getValue().multiply(range.getPointValue()));
            }
            return normalize(value, type);
        }

        /// The range of the value in signed/unsigned interpretation, or the type range if it can wrap around.
        private IntRange getRange(Map<Register, ValueRange> ranges, boolean signed) {
            final BigInteger typeMin = type.getMinimumValue(signed);
            final BigInteger typeMax = type.getMaximumValue(signed);
            final BigInteger modulus = ONE.shiftLeft(type.getBitWidth());

            // The exact sum (without wrap-around), using the narrower interpretation of each register. It is congruent to the value modulo 2^width.
            BigInteger lo = delta(constant, type);
            BigInteger hi = lo.add(spread);
            for (var entry : coefficients.entrySet()) {
                final ValueRange range = ranges.getOrDefault(entry.getKey(), ValueRange.top(type));
                final boolean narrowerSigned = range.sMax().subtract(range.sMin()).compareTo(range.uMax().subtract(range.uMin())) < 0;
                final BigInteger coefficient = delta(entry.getValue(), type);
                final BigInteger a = coefficient.multiply(range.getMin(narrowerSigned));
                final BigInteger b = coefficient.multiply(range.getMax(narrowerSigned));
                lo = lo.add(a.min(b));
                hi = hi.add(a.max(b));
            }

            // Shift the interval so that it starts in the type range. If it then exceeds the type range, the value wraps around.
            final BigInteger shiftedLo = typeMin.add(lo.subtract(typeMin).mod(modulus));
            final BigInteger shiftedHi = shiftedLo.add(hi.subtract(lo));
            // If the offset makes the value wrap around, it could be anything.
            return shiftedHi.compareTo(typeMax) <= 0 ? new IntRange(shiftedLo, shiftedHi) : new IntRange(typeMin, typeMax);
        }
    }


    private record Comparison(Affine left, IntCmpOp op, Affine right) {
        private Comparison negate() {
            return new Comparison(left, op.inverted(), right);
        }
    }

    private record Condition(List<Comparison> terms, boolean isAnd) implements Value {
        private static Condition of(Comparison cmp) { return new Condition(List.of(cmp), true); }

        private Condition negate() {
            return new Condition(terms.stream().map(Comparison::negate).toList(), terms.size() == 1 || !isAnd);
        }

        /// `x && y` or `x || y`
        private static Condition combine(Condition x, boolean isAnd, Condition y) {
            final boolean fits = (x.terms.size() == 1 || x.isAnd == isAnd) && (y.terms.size() == 1 || y.isAnd == isAnd);
            if (!fits) return null;
            final List<Comparison> terms = new ArrayList<>(x.terms);
            terms.addAll(y.terms);
            return new Condition(terms, isAnd);
        }
    }


    /// Used during the simulation of a loop iteration to compute the affine values.
    private static final class Evaluator implements ExpressionVisitor<Value> {

        private Map<Register, Value> state;

        private Value evaluate(Expression expr, Map<Register, Value> state) {
            this.state = state;
            return expr.accept(this);
        }

        @Override
        public Value visitExpression(Expression expr) {
            return null;
        }

        @Override
        public Value visitRegister(Register reg) {
            return state.get(reg);
        }

        @Override
        public Value visitIntLiteral(IntLiteral lit) {
            return Affine.of(lit.getValue(), lit.getType());
        }

        @Override
        public Value visitIntBinaryExpression(IntBinaryExpr expr) {
            final Value l = expr.getLeft().accept(this);
            final Value r = expr.getRight().accept(this);

            if (l instanceof Condition x && r instanceof Condition y) {
                // bitwise and/or of two 0/1 values (e.g. "ITE(a, 1, 0) & ITE(b, 1, 0)")
                return switch (expr.getKind()) {
                    case AND -> Condition.combine(x, true, y);
                    case OR -> Condition.combine(x, false, y);
                    default -> null;
                };
            }
            if (!(l instanceof Affine left && r instanceof Affine right)) return null;

            return switch (expr.getKind()) {
                case ADD -> left.add(right);
                case SUB -> left.sub(right);
                case MUL -> left.isConstant() ? right.scale(left.constant()) : right.isConstant() ? left.scale(right.constant()) : null;
                // Shifting by at least the bit width shifts out all bits (as in the encoding).
                case LSHIFT -> !right.isConstant() ? null
                        : right.constant().compareTo(BigInteger.valueOf(left.type().getBitWidth())) >= 0 ? Affine.of(ZERO, left.type())
                        : left.scale(ONE.shiftLeft(right.constant().intValueExact()));
                default -> null;
            };
        }

        @Override
        public Value visitIntUnaryExpression(IntUnaryExpr expr) {
            if (!(expr.getOperand().accept(this) instanceof Affine operand)) return null;

            final Affine negated = operand.scale(ONE.negate());
            return switch (expr.getKind()) {
                case MINUS -> negated;
                case NOT -> negated.add(Affine.of(ONE.negate(), negated.type()));
                default -> null;
            };
        }

        @Override
        public Value visitIntCmpExpression(IntCmpExpr expr) {
            final Value left = expr.getLeft().accept(this);
            final Value right = expr.getRight().accept(this);

            if (left instanceof Affine l && right instanceof Affine r) {
                // Comparisons of values with a spread have no single truth value.
                return l.spread().signum() == 0 && r.spread().signum() == 0 ? Condition.of(new Comparison(l, expr.getKind(), r)) : null;
            }
            // Check for (in)equality tests between a comparison result and the constants 0 or 1.
            final Value other = left instanceof Condition ? right : left;
            if (!((left instanceof Condition || right instanceof Condition)
                    && other instanceof Affine constant && constant.isConstant()
                    && constant.constant().compareTo(ONE) <= 0
                    && (expr.getKind() == IntCmpOp.EQ || expr.getKind() == IntCmpOp.NEQ))
            ) return null;

            final Condition cmp = (Condition) (left instanceof Condition ? left : right);
            final boolean testsForTrue = (expr.getKind() == IntCmpOp.EQ) == (constant.constant().signum() != 0);
            return testsForTrue ? cmp : cmp.negate();
        }

        @Override
        public Value visitBoolUnaryExpression(BoolUnaryExpr expr) {
            return expr.getOperand().accept(this) instanceof Condition cmp ? cmp.negate() : null; // just negation
        }

        @Override
        public Value visitBoolBinaryExpression(BoolBinaryExpr expr) {
            if (expr.getKind() == BoolBinaryOp.IFF // IFF would need nested conditions
                    || !(expr.getLeft().accept(this) instanceof Condition x
                    && expr.getRight().accept(this) instanceof Condition y)) {
                return null;
            }
            return Condition.combine(x, expr.getKind() == BoolBinaryOp.AND, y);
        }

        @Override
        public Value visitITEExpression(ITEExpr expr) {
            // Check for the conversion of a comparison result to an integer.
            if (!(expr.getCondition().accept(this) instanceof Condition cmp
                    && expr.getTrueCase().accept(this) instanceof Affine t && t.isConstant()
                    && expr.getFalseCase().accept(this) instanceof Affine f && f.isConstant()
                    && t.constant().add(f.constant()).equals(ONE))
            ) {
                return null;
            }
            return f.constant().signum() == 0 ? cmp : cmp.negate();
        }
    }


    /// A single term of an ExitCondition. It denotes that each loop iteration k the term evaluates to `start + step_0 + ... + step_k-1 op limit`
    /// where each step is within `stepRange` and `start`/`limit` are evaluated at loop entry. For NEQ, `stepRange` is exact.
    private record ExitEvolution(Affine start, IntRange stepRange, IntCmpOp op, Affine limit) {

        private Set<Register> getRegisters() {
            final Set<Register> registers = new LinkedHashSet<>(start.coefficients().keySet());
            registers.addAll(limit.coefficients().keySet());
            return registers;
        }

        private IntRange getBackJumpCount(Map<Register, ValueRange> inputRanges) {
            final IntegerType type = start.type();
            final int width = type.getBitWidth();
            if (op == IntCmpOp.NEQ) {
                // We solve step * k == limit - start modulo 2^width for k:
                // step can be expressed as 2^t * odd. If 2^t divides (limit - start), then k = ((limit - start) * odd^-1) >> t.
                final BigInteger startPoint = start.evaluate(inputRanges);
                final BigInteger limitPoint = limit.evaluate(inputRanges);
                if (!stepRange.isPoint() || startPoint == null || limitPoint == null) return IntRange.atLeast(ZERO);

                final BigInteger modulus = ONE.shiftLeft(width);
                final BigInteger unsignedStep = IntegerHelper.normalizeUnsigned(stepRange.lb(), width);
                final BigInteger distance = limitPoint.subtract(startPoint).mod(modulus);
                final int twoExponent = unsignedStep.getLowestSetBit();

                if (distance.signum() != 0 && distance.getLowestSetBit() < twoExponent) {
                    return IntRange.atLeast(ZERO); // The counter never reaches the limit.
                }

                final BigInteger oddInverse = unsignedStep.shiftRight(twoExponent).modInverse(modulus);
                return IntRange.point(distance.multiply(oddInverse).mod(modulus).shiftRight(twoExponent));
            } else if (op == IntCmpOp.EQ) {
                // Every step in an evolution changes the value, so it can only be equal to the limit at the first check.
                final BigInteger startPoint = start.evaluate(inputRanges);
                final BigInteger limitPoint = limit.evaluate(inputRanges);
                if (startPoint == null || limitPoint == null) return new IntRange(ZERO, ONE);
                return IntRange.point(startPoint.equals(limitPoint) ? ONE : ZERO);
            }

            final boolean signed = op.isSigned();
            final boolean countsUp = op.isLessCategory();
            final boolean strict = op.isStrict();
            if (countsUp != (stepRange.lb().signum() > 0)) return IntRange.atLeast(ZERO); // evolution moves away from the limit

            final BigInteger slowest = stepRange.lb().abs().min(stepRange.ub().abs());
            final BigInteger fastest = stepRange.lb().abs().max(stepRange.ub().abs());
            final IntRange startRange = start.getRange(inputRanges, signed);
            final IntRange limitRange = limit.getRange(inputRanges, signed);
            // Max iterations: earliest start, furthest limit, slowest step. Min iterations: the opposite.
            final BigInteger max = iterations(countsUp ? startRange.lb() : startRange.ub(), countsUp ? limitRange.ub() : limitRange.lb(), slowest, countsUp, strict);
            final BigInteger min = iterations(countsUp ? startRange.ub() : startRange.lb(), countsUp ? limitRange.lb() : limitRange.ub(), fastest, countsUp, strict);
            // The loop gets exited once the evolution reaches or steps over the limit: this must happen without overflow.
            final BigInteger maxSpace = strict ? fastest.subtract(ONE) : fastest;
            final boolean noOverflow = countsUp
                    ? limitRange.ub().add(maxSpace).compareTo(type.getMaximumValue(signed)) <= 0
                    : limitRange.lb().subtract(maxSpace).compareTo(type.getMinimumValue(signed)) >= 0;

            // A start or limit that only the type bounds gives no useful upper bound.
            final var typeMin = type.getMinimumValue(signed);
            final var typeMax = type.getMaximumValue(signed);
            final boolean notTypeBounded = countsUp
                    ? !startRange.lb().equals(typeMin) && !limitRange.ub().equals(typeMax)
                    : !startRange.ub().equals(typeMax) && !limitRange.lb().equals(typeMin); // @Note(luca): I think this is a good thing to do... maybe for small types, but eh...

            return new IntRange(min, noOverflow && notTypeBounded ? max : null);
        }

        /// The number of iterations from `start` to `limit` with `step`.
        private static BigInteger iterations(BigInteger start, BigInteger limit, BigInteger step, boolean countsUp, boolean strict) {
            final BigInteger distance = countsUp ? limit.subtract(start) : start.subtract(limit);
            if (strict ? distance.signum() <= 0 : distance.signum() < 0) return ZERO; // never entered
            // strict: k = ceil(distance / step), non-strict: k = floor(distance / step) + 1
            return strict ? distance.add(step).subtract(ONE).divide(step) : distance.divide(step).add(ONE);
        }
    }


    /// The evolution of a term of an exit condition, or `null` if it has none (e.g. both sides change or the step is unknown).
    private static ExitEvolution computeEvolution(Comparison cond, SimState finalState) {
        final IntRange leftStep = computeStep(cond.left(), finalState.registerValues());
        final IntRange rightStep = computeStep(cond.right(), finalState.registerValues());
        if (leftStep == null || rightStep == null) return null;

        final boolean leftEvolves = !(leftStep.lb().signum() == 0 && leftStep.ub().signum() == 0);
        final boolean rightEvolves = !(rightStep.lb().signum() == 0 && rightStep.ub().signum() == 0);

        if (leftEvolves && !rightEvolves && hasFixedSign(leftStep)) {
            return new ExitEvolution(cond.left(), leftStep, cond.op(), cond.right());
        } else if (!leftEvolves && rightEvolves && hasFixedSign(rightStep)) {
            return new ExitEvolution(cond.right(), rightStep, cond.op().reverse(), cond.left());
        } else if (cond.op() == IntCmpOp.NEQ && leftStep.isPoint() && rightStep.isPoint() && !leftStep.lb().equals(rightStep.lb())) {
            // "x != y" is equivalent to "x - y != 0" even if overflows occur (unlike for inequalities).
            final IntegerType type = cond.left().type();
            final BigInteger step = delta(leftStep.lb().subtract(rightStep.lb()), type);
            return new ExitEvolution(cond.left().sub(cond.right()), IntRange.point(step), IntCmpOp.NEQ, Affine.of(ZERO, type));
        }
        return null;
    }

    private static boolean hasFixedSign(IntRange step) {
        return step.lb().signum() != 0 && step.lb().signum() == step.ub().signum();
    }


    private record ExitCheck(List<ExitEvolution> terms, boolean isAnd, boolean allTermsHaveEvolutions, boolean checkedEveryIteration) {
        /// Bounds the first iteration in which the exit condition holds (i.e., the continue condition fails).
        private IntRange getBackJumpCount(Map<Register, ValueRange> inputRanges) {
            final List<IntRange> counts = terms.stream().map(term -> term.getBackJumpCount(inputRanges)).toList();
            final List<BigInteger> maxima = counts.stream().map(IntRange::ub).toList();

            if (isAnd) {
                // Fails at the first failing term: each known term bounds it from above. Only if we know all terms, the earliest of them bounds it from below.
                final BigInteger max = maxima.stream().filter(Objects::nonNull).min(Comparator.naturalOrder()).orElse(null);
                final BigInteger min = allTermsHaveEvolutions ? counts.stream().map(IntRange::lb).min(Comparator.naturalOrder()).orElseThrow() : ZERO;
                return new IntRange(min, max);
            } else {
                // Fails once all terms have failed, so not before any known term fails for the first time, and only if failed terms stay failed.
                final BigInteger min = counts.stream().map(IntRange::lb).max(Comparator.naturalOrder()).orElse(ZERO);
                final boolean staysFailed = allTermsHaveEvolutions && !maxima.contains(null) && terms.stream().noneMatch(term -> term.op() == IntCmpOp.NEQ || term.op() == IntCmpOp.EQ);
                final BigInteger max = staysFailed ? maxima.stream().max(Comparator.naturalOrder()).orElseThrow() : null;
                return new IntRange(min, max);
            }
        }
    }


    /// Describes how often a loop takes its backjump as a function of the register values at loop entry.
    /// The same counter is used statically with value input ranges and, after verification, with the concrete values of an execution.
    public record LoopCounter(List<ExitCheck> exits, boolean knowsAllExits) {

        public Stream<Register> getInputRegisters() {
            return exits.stream()
                    .flatMap(exit -> exit.terms().stream())
                    .flatMap(term -> term.getRegisters().stream())
                    .distinct();
        }

        public IntRange getBackJumpCount(Map<Register, ValueRange> inputRanges) {
            // Every exit that is checked in every iteration bounds the loop from above.
            final BigInteger max = exits.stream().filter(ExitCheck::checkedEveryIteration)
                    .map(exit -> exit.getBackJumpCount(inputRanges).ub()).filter(Objects::nonNull)
                    .min(Comparator.naturalOrder()).orElse(null);

            // If we know all ways out, the loop cannot leave before the earliest exit applies.
            final BigInteger min = knowsAllExits
                    ? exits.stream().map(exit -> exit.getBackJumpCount(inputRanges).lb()).min(Comparator.naturalOrder()).orElseThrow()
                    : ZERO;

            return new IntRange(min, max);
        }
    }


    /// Computes the range [min, max] of the amount by which the value changes per iteration, or `null` if it is not a constant range.
    private static IntRange computeStep(Affine value, Map<Register, Value> finalRegisterValues) {
        BigInteger min = ZERO;
        BigInteger max = ZERO;

        for (Map.Entry<Register, BigInteger> entry : value.coefficients().entrySet()) {
            final var reg = entry.getKey();

            if (!(finalRegisterValues.get(reg) instanceof Affine affine)) return null;
            final Affine step = affine.sub(Affine.of(reg));
            if (!step.coefficients().isEmpty()) return null;
            final BigInteger stepMin = IntegerHelper.normalizeSigned(step.constant(), affine.type().getBitWidth());
            final BigInteger stepMax = stepMin.add(step.spread());
            if (stepMax.compareTo(affine.type().getMaximumValue(true)) > 0) return null;
            final IntRange regStep = new IntRange(stepMin, stepMax);

            final BigInteger coeff = IntegerHelper.normalizeSigned(entry.getValue(), value.type().getBitWidth());
            final BigInteger a = coeff.multiply(regStep.lb());
            final BigInteger b = coeff.multiply(regStep.ub());
            min = min.add(a.min(b));
            max = max.add(a.max(b));
        }

        final boolean fits = min.compareTo(value.type().getMinimumValue(true)) >= 0
                && max.compareTo(value.type().getMaximumValue(true)) <= 0;

        return fits ? new IntRange(min, max) : null;
    }
}
