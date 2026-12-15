package com.ssuai.domain.auth.saint;

import java.util.function.Supplier;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Runs the short credential writes of {@link SaintSessionStore} apart from the u-SAINT call itself. */
@Component
class SaintSessionTransactions {

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    <T> T inNewTransaction(Supplier<T> operation) {
        return operation.get();
    }
}
