# SQL

Explicit column mapping and parameterised JDBC queries. Requires a JDBC driver
provided by the application. H2 is a test dependency only.

```clojure
(require '[clojure-libs.sql.scan :as scan]
         '[clojure-libs.sql.query :as sql])

(def users (scan/mapper (scan/column "ID" :id)
                        (scan/column "NAME" :name)))
(sql/query-all connection users ["select id, name from users where id > ?" 10])
(sql/query-one connection users ["select id, name from users where id = ?" 11])
(sql/exec! connection ["update users set name = ? where id = ?" "Alice" 11])
(transduce (take 5) conj []
           (sql/query connection users ["select id, name from users order by id"]))
```

Column labels are exact and case sensitive. Use SQL aliases when a driver changes
their casing. Unknown columns are ignored. Missing bindings are omitted. A 3rd
argument to `scan/column` converts a JDBC value, including SQL NULL as nil.

Queries accept a `java.sql.Connection`, `javax.sql.DataSource`, or JDBC URL.
Borrowed connections stay open. Connections opened from a data source or URL close
after the operation. Cursors open only during reduction and close on completion,
early termination, mapper failures, reducer failures, and SQL errors. They are
reducible, not lazy sequences. Reduce them inside the transaction that owns them.

`exec!` returns an update count. Pass `{:return-keys? true}` for generated keys,
returned as vectors in driver column order. Driver support varies.

```clojure
(sql/with-transaction
  connection
  (fn [tx]
    (sql/exec! tx ["insert into users (id, name) values (?, ?)" 12 "Bob"])
    {:ok 12}))

;; Use your Result library's error predicate without coupling the SQL module to it.
(sql/with-transaction connection operation
                      {:rollback? #(contains? % :error)})
```

Transactions commit successful values and roll back thrown exceptions or values
recognised by `:rollback?`. Results are returned unchanged. JDBC and conversion
errors throw rather than being wrapped in a bespoke Result or Option. No row is
nil. Nested transactions are rejected. Transaction connections must not be used
concurrently. Discard a borrowed connection if rollback fails. Auto-commit is not
restored in that case, since doing so could commit the failed operation. This
module does not manage pools, retries, or savepoints.

Ported from `go-libs/sql` at revision
`71d13e4567caa8d5edbb2cd3ec5382b40a54f0f7`. Go struct pointer bindings become
explicit map bindings. Unlike the original streaming API, cursor errors are not
silently discarded.

Run `clojure -M:test` in this directory.
