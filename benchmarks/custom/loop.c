#include <assert.h>
#include <dat3m.h>

// complex conditions
int loop_1(int n) {
    int acc = 0;
    for (int i = 0; i < n && i < 10; i++) {
        acc += 1;
    }
    return acc;
}

// decrement
int loop_2(int n) {
    int acc = 0;
    for (int i = n; i > 0; i--) {
        acc += 1;
    }
    return acc;
}

// no unique increment
int loop_3(int n) {
    int acc = 0;
    for (int i = 0; i < n; ) {
        if (i & 0x1) i += 1;
        else         i += 2;
        acc += 1;
    }
    return acc;
}

// while
int loop_4(int n) {
    int acc = 0;
    int i = n;
    while (i --> 0) {
        acc += 1;
    }
    return acc;
}

// geometric sequence
int loop_5(int n) {
    int acc = 0;
    for (int i = n / 2; i > 0; i /= 2) {
        acc += i;
    }
    return acc;
}

// maybe overflow
int loop_6(int n) {
    int acc = 0;
    for (int i = __VERIFIER_nondet_int(); i < n; i += 3) {
        acc += 1;
    }
    return acc;
}

// inequality
int loop_7(int n) {
    int acc = 0;
    for (int i = 0; i != n; i += 3) {
        acc += 1;
    }
    return acc;
}

int main(void) {
    int n = 20;
    //int result = loop_1(n);
    //int result = loop_2(n);
    //int result = loop_3(n);
    //int result = loop_4(n);
    //int result = loop_5(n);
    //int result = loop_6(n);
    int result = loop_7(n);
    assert(result <= n);
}
