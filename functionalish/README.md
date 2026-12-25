# functionalish

An idiomatic Clojure port of the functional areas in
[`natalie-o-perret/go-libs`](https://github.com/natalie-o-perret/go-libs/tree/71d13e4567caa8d5edbb2cd3ec5382b40a54f0f7/functionalish).
This module uses Clojure 1.12.7 and the JDK, with no extra runtime dependencies.
It is a behavioural port, not a source-compatible Go API.

## Namespaces and examples

```clojure
(require '[clojure-libs.functionalish.option :as o]
         '[clojure-libs.functionalish.result :as r]
         '[clojure-libs.functionalish.validation :as v]
         '[clojure-libs.functionalish.seq :as s]
         '[clojure-libs.functionalish.taskseq :as t]
         '[clojure-libs.functionalish.pseq :as p])

(o/some? (o/some nil))                       ; => true
(o/unwrap-or (o/some false) :missing)         ; => false
(-> (o/some 4) (o/map inc) (o/bind o/some))  ; => Some 5
(r/traverse #(if (pos? %) (r/ok %) (r/err :negative)) [1 -2 3])
; => Err :negative, without calling the function for 3
(v/mapn vector (v/failure :name) (v/failure :email))
; => Failure [:name :email]
(s/choose identity [(o/some nil) (o/none) (o/some false)])
; => (nil false)
(p/map #(* % %) (range 6) {:workers 2})       ; => [0 1 4 9 16 25]

(def pipeline
  (-> (t/from-seq (range 1 10))
      (t/map-async (fn [_ value] (* 2 value)))
      (t/filter-async (fn [_ value] (zero? (mod value 4))))
      (t/take 2)))
(t/to-vector pipeline)                      ; => {:values [4 8] :error nil}
```

Construct containers with their functions, not by editing record fields.
`Some nil`, `Some false`, `Ok nil`, `Err nil`, and `Failure nil` are explicit states.
Container functions take their container first for `->`.
Sequence functions take functions and parameters before the input collection.
`pseq` takes an optional options map after the input.

| Namespace | Public operations |
| --- | --- |
| `option` | `some`, `none`, `some?`, `none?`, `unwrap`, `unwrap-or`, `unwrap-or-else`, `map`, `bind`, `filter`, `or-else`, `tee`, `tee-none`, `zip`, `zip-with`, `flatten`, `contains?`, `to-vector` |
| `result` | `ok`, `err`, `ok?`, `err?`, `try-call`, `unwrap`, `unwrap-err`, `unwrap-or`, `unwrap-or-else`, `map`, `map-err`, `bind`, `or-else`, `tee`, `tee-err`, `zip`, `zip-with`, `flatten`, `contains?`, `from-option`, `to-option`, `sequence`, `traverse` |
| `validation` | `success`, `failure`, `success?`, `failure?`, `unwrap`, `unwrap-errors`, `unwrap-or`, `unwrap-or-else`, `map`, `map-error`, `bind`, `mapn`, `apply`, `sequence`, `traverse`, `from-option`, `from-result`, `to-option`, `to-result` |
| `seq` | `choose`, `try-pick`, `try-head`, `try-last`, `try-item`, `try-find`, `try-find-index`, `try-find-back`, `try-find-index-back`, `try-exactly-one`, `try-reduce`, `try-reduce-back`, `fold-back`, `scan-back`, `map-fold`, `distinct-by`, `insert-at`, `remove-at`, `update-at`, `permute`, `split-into`, `transpose`, `unfold`, `compare-with`, `try-min-by`, `try-max-by`, `try-average`, `try-average-by` |
| `taskseq` | `from-seq`, `map-async`, `filter-async`, `take`, `for-each`, `to-vector`, `cancellation-token`, `cancel!`, `cancellation-cause`, `check-cancelled!`, `error-causes` |
| `pseq` | `map`, `filter`, `collect`, `choose`, `for-each`, `reduce`, `group-by`, `count-by-key`, `partition`, `sum`, `sum-by`, `exists?`, `for-all?` |

`result` short-circuits on the first error.
`validation/sequence`, `traverse`, `apply` and `mapn` collect all errors in input order.
`validation/bind` deliberately short-circuits.
`failure` requires at least one error.
`try-call` catches ordinary JVM exceptions and keeps the original exception as its cause.
It does not swallow JVM errors or thread interruption.
`unwrap` on the wrong state throws `ExceptionInfo`.

## Native collection migration

There are no wrapper namespaces for `slice`, `list`, `set`, `tuple`, `kv` or `pipe`.
Use the expressions below with `clojure.core`, `clojure.set` as `sets`, and the aliases above.
Operations on persistent Clojure collections do not mutate their inputs.

| Go API or family | Clojure replacement |
| --- | --- |
| `seq.OfSlice`, `FromIter`, `slice.FromSlice`, `list.All` | A seqable collection, `seq`, or `vec` when eager output is needed. Go iterator functions must be rewritten as Clojure sources |
| `slice.Of`, `list.Of`, `FromSlice` | `[a b]`, `(vec xs)`, or `(apply list xs)` |
| `Empty`, `Singleton` | `[]`, `[value]` |
| `Range`, `RangeStep` | `(range start end step)`, reject zero step in the caller |
| `Replicate`, `Init`, `InitInfinite` | `(repeat n value)`, `(map f (range n))`, `(map f (range))` |
| `Map`, `Mapi`, `Indexed` | `(map f xs)`, `(map-indexed f xs)`, `(map-indexed vector xs)` |
| `Filter`, `Exclude` | `(filter pred xs)`, `(remove pred xs)` |
| `Collect`, `Concat` | `(mapcat f xs)`, `(mapcat identity collections)` |
| `Choose`, `TryPick` | `(s/choose f xs)`, `(s/try-pick f xs)` |
| `Append` | `(concat xs ys zs)`, `(into xs values)` for eager vector append |
| `Truncate`, `Skip`, `TakeWhile`, `SkipWhile`, `Tail` | `take`, `drop`, `take-while`, `drop-while`, `rest` |
| `Cycle`, `Rev` | `cycle`, `reverse` |
| `SortWith`, `SortBy`, `SortByDescending` | `(sort cmp xs)`, `(sort-by key-fn xs)`, `(sort-by key-fn #(compare %2 %1) xs)` |
| `Fold`, `Scan` | `(reduce f initial xs)`, `(reductions f initial xs)` |
| `FoldBack`, `ScanBack`, `MapFold` | `s/fold-back`, `s/scan-back`, `s/map-fold` with function first |
| `Reduce`, `ReduceBack` | `s/try-reduce`, `s/try-reduce-back` return Options, including None on empty input |
| `Head`, `TryHead`, `Last`, `TryLast`, `Item`, `At` | `s/try-head`, `s/try-last`, `(s/try-item index xs)` preserve nil and false |
| `ExactlyOne`, `TryExactlyOne` | `(s/try-exactly-one xs)` returns an Option |
| `TryFind`, `TryFindIndex`, backward variants | `s/try-find`, `s/try-find-index`, `s/try-find-back`, `s/try-find-index-back` |
| `Length`, `IsEmpty`, `CountBy` | `(count xs)`, `(empty? xs)`, `(count (filter pred xs))` |
| `Exists`, `ForAll` | `(boolean (some pred xs))`, `(every? pred xs)` |
| `Iter`, `ForEach`, `Iteri` | `(doseq [x xs] (f x))`, `(doseq [[i x] (map-indexed vector xs)] (f i x))` |
| `Distinct`, `DistinctBy` | `(distinct xs)`, `(s/distinct-by key-fn xs)` |
| Sequence `Contains`, `Except` | `(boolean (some #(= value %) xs))`, `(remove #(contains? exclusions %) xs)` with a set of exclusions |
| `InsertAt`, `RemoveAt`, `UpdateAt`, `Permute` | `s/insert-at`, `s/remove-at`, `s/update-at`, `s/permute` with index or function first |
| `Pairwise`, `Windowed`, `ChunkBySize` | `(partition 2 1 xs)`, `(partition n 1 xs)`, `(partition-all n xs)`, guard non-positive n to return `[]` |
| `SplitInto`, `ChunkedToSeq`, `ChunkedSeq.ToSlice`, `ChunkedSeq.ForEach` | `(s/split-into n xs)`, `identity`, `vec`, `(doseq [chunk chunks] (f chunk))` |
| `Zip`, `Zip3`, `ZipWith`, `ZipWith3`, `Map2` | `(map vector a b)`, `(map vector a b c)`, `(map f a b)`, `(map f a b c)` |
| `Unzip` | `(reduce (fn [[a b] [x y]] [(conj a x) (conj b y)]) [[] []] pairs)` |
| `AllPairs` | `(let [ys (vec b)] (for [x a y ys] [x y]))` |
| `Iter2`, `Exists2`, `ForAll2` | `(doseq [[x y] (map vector a b)] (f x y))`, `(boolean (some true? (map pred a b)))`, `(every? true? (map pred a b))` |
| `CompareWith`, `Transpose`, `Unfold` | `(s/compare-with cmp a b)`, `(s/transpose rows)`, `(s/unfold f seed)` |
| `Interleave`, `Intersperse`, `StepBy` | `interleave`, `interpose`, `take-nth` with a positive step |
| `GroupBy`, `CountByKey` | `(group-by key-fn xs)`, `(frequencies (map key-fn xs))` |
| Predicate `Partition` | `(let [m (group-by (comp boolean pred) xs)] [(get m true []) (get m false [])])` |
| `Sum`, `SumBy` | `(reduce + 0 xs)`, `(transduce (map f) + 0 xs)` |
| `Min`, `Max`, `MinBy`, `MaxBy` | `(s/try-min-by identity xs)`, `(s/try-max-by identity xs)`, or use the supplied key function |
| `Average`, `AverageBy` | `(s/try-average xs)`, `(s/try-average-by f xs)` return Options |
| `OfOption`, `OfResult`, `OfMap` | `(o/to-vector option)`, `(o/to-vector (r/to-option result))`, `(seq m)` |
| `ToMap`, `ToMapBy` | `(into {} pairs)`, `(into {} (map (juxt key-fn value-fn)) xs)`, later keys win |

### Sets, maps, tuples and pipes

| Go API or family | Clojure replacement |
| --- | --- |
| Set `Of`, `FromSlice`, `Empty`, `All`, `ToSlice` | `(set xs)`, `#{}`, `seq`, `vec` |
| Set `Add`, `Remove`, `Contains`, `Len`, `IsEmpty` | `conj`, `disj`, `contains?`, `count`, `empty?` |
| Set `Union`, `Intersect`, `Difference`, `IsSubset`, `IsSuperset` | `sets/union`, `sets/intersection`, `sets/difference`, `sets/subset?`, `sets/superset?` |
| Set `SymmetricDifference` | `(sets/union (sets/difference a b) (sets/difference b a))` |
| Set transforms and folds | Use the sequence expressions above, then `(into #{} result)` for set output |
| KV `Of`, `FromSeq`, `ToSeq`, `ToMap`, `Keys`, `Values`, `ContainsKey` | `seq`, `into {}`, `keys`, `vals`, `contains?` |
| KV `MapValues`, `MapKeys`, `Map` | `(update-vals m f)`, `(update-keys m f)`, `(into {} (map (fn [[k v]] (f k v))) m)` |
| KV `Filter`, `Fold` | `(into {} (filter (fn [[k v]] (pred k v))) m)`, `(reduce-kv f initial m)` |
| Tuple `Of`, `Of3`, `Of4`, `PairOf`, `Unpack` | `[a b]`, `[a b c]`, `[a b c d]`, destructuring |
| Tuple `Fst`, `Snd`, `Thd`, `Fth`, `Apply` | `first`, `second`, `(nth t 2)`, `(nth t 3)`, `(apply f t)` |
| Tuple `Swap`, `Extend`, `DropFirst`, `DropSecond`, `DropThird`, `DropFourth` | `reverse`, `conj`, `(vec (s/remove-at index t))` |
| Tuple `MapFirst`, `MapSecond`, `MapThird`, `MapFourth` | `(update t index f)` |
| Tuple `Map`, `Map2`, `Map3`, `Map4` | `(mapv (fn [f x] (f x)) functions t)`, `(mapv f t)` |
| Tuple `FromFunc2`, `ToFunc2` | `(fn [t] (apply f t))`, `(fn [a b] (f [a b]))` |
| `Pipe2` through `Pipe8`, `PipeEndoN`, `Then`, fluent `*Fn` helpers | `->`, `->>`, anonymous functions, `partial`, or `(reduce (fn [v f] (f v)) value functions)` |
| `Compose2` through `Compose4`, `ComposeEndoN` | `(comp last-fn ... first-fn)`, reverse the Go argument order |
| `Tap`, `Identity`, `Const`, `Not` | `(fn [x] (f x) x)`, `identity`, `constantly`, `complement` |
| `And`, `Or` predicates | `every-pred`, `some-fn`, use `boolean` if a strict boolean result is needed |
| `Inc`, `Dec`, `Add`, `Sub`, `Mul`, `Div`, `Negate`, `Abs` | `inc`, `dec`, `#(+ % n)`, `#(- % n)`, `#(* % n)`, `#(quot % n)` for integers or `#(/ % n)`, `-`, `abs` |
| `Clamp` | Check `lo <= hi`, then `#(min hi (max lo %))` |
| `IsTrue`, `IsFalse`, `IsEven`, `IsOdd`, `IsPositive`, `IsNegative` | `true?`, `false?`, `even?`, `odd?`, `pos?`, `neg?` |
| `IsZero`, `IsNonZero` | Choose a domain-specific predicate such as `zero?`, `nil?`, `false?` or `empty?`, there is no universal typed zero value |
| `Flip`, `On` | `(fn [a b] (f b a))`, `(fn [a b] (combine (project a) (project b)))` |
| `Curry`, `Curry2`, `Uncurry`, `Uncurry2` | `(fn [a] (fn [b] (f a b)))`, `(fn [a b] ((f a) b))` |
| `Partial1`, `Partial2` | `(partial f a)`, `(fn [a] (f a b))` |
| Parallel `Of`, `OfSlice`, `Seq`, `ToSlice`, `SumOf` | Pass ordinary collections to `pseq`, use `vec` for eager output, use `p/sum` |
| Parallel `WithWorkers`, fluent `*Fn` helpers | `{:workers n}`, anonymous functions or `partial` instead of a separate fluent type |

## Tasks and parallel execution

Task sequences run synchronously, one element at a time.
Build pipelines without starting work, then consume them with a fresh token if cancellation is needed.
Callbacks receive `[token value]` and throw ordinary exceptions to fail.
A custom source receives `[token yield!]`, yields synchronously, stops when `yield!` returns false,
and returns nil or a Throwable. A source may also throw an exception.
It owns resource cleanup, normally in `finally`.
`to-vector` keeps values emitted before an error.
`for-each` returns an error or nil.
Operation errors, source cleanup errors and cancellation causes are retained together.
Inspect originals with `error-causes`.
For joined errors, `ex-cause` returns the 1st error and `.getSuppressed` returns the rest.

```clojure
(def token (t/cancellation-token))
(t/cancel! token) ; another thread can cancel during consumption
(t/to-vector pipeline token) ; => {:values [] :error <CancellationException>}
(p/map expensive-fn input {:workers 4 :cancel-token token}) ; throws the cancellation cause
```

`cancellation-token` also accepts a `java.time.Instant` deadline or a `java.time.Duration`
timeout starting at token creation. Both use monotonic elapsed time after creation.
Expiry is observed by `cancellation-cause`, `check-cancelled!`, `cancel!` and pipeline checkpoints,
without a scheduler or background thread. An expired token retains one original `TimeoutException`
with message `taskseq: deadline exceeded`. Use `cancellation-cause`, not raw dereferencing, to observe expiry.
The 1st recorded cause wins. Manual cancellation before expiry stays the cause after the deadline.
`cancel!` checks expiry before recording a new manual cause, so an already expired deadline wins.
Create a fresh token for each consumption when a fresh timeout is needed.

```clojure
(def timeout-token (t/cancellation-token (java.time.Duration/ofSeconds 5)))
(def deadline-token
  (t/cancellation-token (.plusSeconds (java.time.Instant/now) 5)))
(t/to-vector pipeline timeout-token)
(p/map expensive-fn input {:workers 4 :cancel-token deadline-token})
```

Parallel operations materialise finite input, divide it into balanced chunks and use at most
`:workers` threads. The default is the JVM's available processor count.
Zero and negative worker counts use that default.
Results and groups retain source order, but side effects run concurrently.
`reduce` requires an associative function and returns an Option.
Worker exceptions propagate, cancel outstanding futures and shut down the operation's executor.
Predicate searches stop scheduling callbacks within chunks once a match is observed.
Observed cancellation or deadline expiry also interrupts outstanding workers.

## Parity and limits

- Option `Empty` maps to `none`, `DefaultWith` maps to `unwrap-or-else`, and `ToSlice` maps to `to-vector`.
- Validation `Map2` through `Map5` use variadic `mapn`. Generic methods, type aliases, numeric constraints,
  fluent wrappers and Go benchmarks are intentionally not reproduced.
- Clojure lazy sequences cache realised values and may evaluate chunked inputs ahead.
  Task pipelines are reusable, but lifting a cached sequence does not rerun its source side effects.
  Use a custom task source when exact pull counts, fresh I/O or resource ownership matter.
- Tokens support cooperative deadlines, not Go context parents, values, done channels or timer notifications.
  An absolute Instant is converted once at token creation, so later wall-clock changes do not move it.
  Cancellation is cooperative between callbacks. It cannot force blocked, non-cooperative code to stop.
  Callbacks should check the token and honour thread interruption during long work.
- Core `interleave` stops at the shorter input. Upstream can emit one extra element from its 1st input.
  Core indexing and insertion rules differ. The `seq` editing functions use upstream Seq's no-op
  out-of-range behaviour, not Slice and List's strict bounds checks. `permute` additionally rejects invalid bijections.
- Nested sequences replace `ChunkedSeq`, vectors replace fixed-arity tuples, and maps and sets have
  no promised iteration order. Use `vec` or `set` explicitly when the output representation matters.
- JVM number types, checked overflow, floating-point comparison and division follow Clojure,
  not Go's unsigned types, machine-width wrapping or integer `/` semantics.
- Tests cover representative upstream behaviours and JVM-specific edge cases, not every Go domain fixture
  or performance claim. No claim of source, wire or complete edge-case parity is made.

## Run

From `functionalish/`:

```sh
clojure -M:test
clojure -M -e "(doseq [n '[option result validation seq taskseq pseq]] (require (symbol (str \"clojure-libs.functionalish.\" n))))"
```
