package clojure_libs.benchmark;

import clojure.lang.IFn;
import clojure.lang.RT;
import clojure.lang.Symbol;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(value = 1, jvmArgsAppend = {"-Xms256m", "-Xmx256m"})
public class LibraryBenchmark {
    @Param({"json-decode", "json-stream", "yaml-format", "irc-parse", "bencode-decode", "task-pipeline"})
    public String operation;

    private IFn function;

    @Setup
    public void setup() {
        RT.var("clojure.core", "require").invoke(Symbol.intern("benchmarks"));
        function = (IFn) RT.var("benchmarks", "operation").invoke(operation);
    }

    @Benchmark
    public Object run() {
        return function.invoke();
    }
}
