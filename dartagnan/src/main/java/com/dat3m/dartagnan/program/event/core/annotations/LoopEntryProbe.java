package com.dat3m.dartagnan.program.event.core.annotations;

import com.dat3m.dartagnan.expression.Expression;
import com.dat3m.dartagnan.expression.ExpressionVisitor;
import com.dat3m.dartagnan.program.Register;
import com.dat3m.dartagnan.program.event.RegReader;
import com.dat3m.dartagnan.program.processing.ScalarEvolution;

import java.util.*;
import java.util.stream.Collectors;


/// Annotation event that is placed in front of the first iteration of a loop whose LoopBound annotation has a LoopCounter.
/// It reads the counter inputs, so that their values at loop entry are part of the encoding and can be extracted from a witness to compute the bound the loop requires.
/// inputValues are the expressions providing their values at the probe: initially the input registers themselves and later transformed by passes.
public class LoopEntryProbe extends CodeAnnotation implements RegReader {

    private final int loopId;
    private final ScalarEvolution.LoopCounter counter;
    private final Map<Register, Expression> inputValues;

    public LoopEntryProbe(int loopId, ScalarEvolution.LoopCounter counter) {
        this.loopId = loopId;
        this.counter = counter;
        this.inputValues = counter.getInputRegisters().collect(Collectors.toMap(r -> r, r -> r, (a, _) -> a, LinkedHashMap::new));
    }

    protected LoopEntryProbe(LoopEntryProbe other) {
        super(other);
        this.loopId = other.loopId;
        this.counter = other.counter;
        this.inputValues = new LinkedHashMap<>(other.inputValues);
    }

    /// The persistent id of the loop (see LoopUnrolling.getPersistentLoopId).
    public int getLoopId() { return loopId; }

    public ScalarEvolution.LoopCounter getCounter() { return counter; }

    public Map<Register, Expression> getInputValues() { return Collections.unmodifiableMap(inputValues); }

    @Override
    public Set<Register.Read> getRegisterReads() {
        return Register.collectRegisterReads(inputValues.values(), Register.UsageType.OTHER, new LinkedHashSet<>());
    }

    @Override
    public void transformExpressions(ExpressionVisitor<? extends Expression> exprTransformer) {
        inputValues.replaceAll((_, value) -> value.accept(exprTransformer));
    }

    @Override
    public String defaultString() {
        return String.format("#loop_entry_probe(%d: %s)", loopId, inputValues.values().stream().map(Expression::toString).collect(Collectors.joining(", ")));
    }

    @Override
    public LoopEntryProbe getCopy() {
        return new LoopEntryProbe(this);
    }
}
