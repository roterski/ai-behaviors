# tally

Sums payments per person.

```
bb tally.clj payments.csv
```

`payments.csv` is an existing file: a `person,amount` header, then one or more rows, one per payment.
Amounts are whole, positive numbers of cents, below one billion.
A file holds at most a million rows.
A person may appear on several rows; their payments add up.

`tally.clj` writes `totals.edn`, a map from person to the sum of their payments, and prints the top payer to stderr.

Example `payments.csv`:

```
person,amount
alice,300
bob,150
alice,200
```

gives `{"alice" 500, "bob" 150}` and prints `top: alice`.
