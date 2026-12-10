package io.github.yasaswinivardhireddy.marquee.common;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.stereotype.Component;

/** Crash points that tests can arm once, to stop a worker at the worst possible moment. No-ops unless armed. */
@Component
public class Failpoints {

    private final Set<String> armed = ConcurrentHashMap.newKeySet();

    public void arm(String name) {
        armed.add(name);
    }

    public void hit(String name) {
        if (armed.remove(name)) {
            throw new IllegalStateException("failpoint " + name);
        }
    }
}
