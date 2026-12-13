package com.dat3m.dartagnan.program.event.core.annotations;

import com.dat3m.dartagnan.exception.MalformedProgramException;
import com.dat3m.dartagnan.expression.Expression;
import com.dat3m.dartagnan.expression.ExpressionVisitor;
import com.dat3m.dartagnan.expression.integers.IntLiteral;
import com.dat3m.dartagnan.expression.type.IntegerType;
import com.dat3m.dartagnan.program.Register;
import com.dat3m.dartagnan.program.event.RegReader;
import com.dat3m.dartagnan.program.processing.ScalarEvolution;
import com.google.common.base.Preconditions;

import java.util.LinkedHashSet;
import java.util.Set;

public class LoopBound extends CodeAnnotation implements RegReader {

    private Expression bound;
    private final boolean isSoft;
    private final ScalarEvolution.LoopCounter counter;

    public Expression getBound() {
        return bound;
    }

    public boolean isSoft() {
        return isSoft;
    }

    public ScalarEvolution.LoopCounter getCounter() {
        return counter;
    }

    public int getConstantBound() {
        Preconditions.checkState(this.bound instanceof IntLiteral, "Non-literal bound: %s", bound);
        int bound = ((IntLiteral)this.bound).getValueAsInt();
        if (bound <= 0) {
            throw new MalformedProgramException("Non-positive loop bound annotation: " + this);
        }
        return bound;
    }

    public LoopBound(Expression bound, boolean isSoft, ScalarEvolution.LoopCounter counter) {
        Preconditions.checkArgument(bound.getType() instanceof IntegerType);
        this.bound = bound;
        this.isSoft = isSoft;
        this.counter = counter;
    }

    protected LoopBound(LoopBound other) {
        super(other);
        this.bound = other.bound;
        this.isSoft = other.isSoft;
        this.counter = other.counter;
    }

    @Override
    public String defaultString() {
        return String.format("#__VERIFIER_loop_bound(%s)%s", bound, isSoft ? " [soft]" : "");
    }

    @Override
    public LoopBound getCopy() {
        return new LoopBound(this);
    }

    @Override
    public Set<Register.Read> getRegisterReads() {
        return Register.collectRegisterReads(bound, Register.UsageType.OTHER, new LinkedHashSet<>());
    }

    @Override
    public void transformExpressions(ExpressionVisitor<? extends Expression> exprTransformer) {
        this.bound = bound.accept(exprTransformer);
    }
}
