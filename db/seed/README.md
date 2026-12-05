# Harbor Supply Co. demo company

A fictional wholesale supplier with two years of history (January 2025 to
30 November 2026), spread over three sources so dashboards and LLM questions
get a realistic test, including questions that cross databases.

| Source | Where | Tables |
|---|---|---|
| `sales` | Postgres schema `sales` | customers, products, orders, order_items |
| `operations` | Postgres schema `operations` | departments, employees, expenses |
| `accounting` | MySQL database `accounting` (container `accounting-db`, host port 3307) | invoices, payments, refunds |

Links to try in the console:

- `accounting.invoices.customer_id` to `sales.customers.id` and
  `accounting.invoices.order_id` to `sales.orders.id` are proposed
  automatically because the names match. Confirm them on the Relationships
  screen. Columns that already have a foreign key (payments and refunds to
  invoices, orders to customers) get no cross-database guesses.
- `sales.customers.sales_rep_id` to `operations.employees.id` is not proposed,
  because the names don't match. Add it on the Links screen.

The data has deliberate rough edges: cancelled and returned orders, refunds,
void, open and overdue invoices, and pending or rejected expenses. Questions
about "revenue" only come out right if those are handled correctly.

## Answer key

[`answer-key.md`](answer-key.md) lists the correct totals: yearly sales,
invoiced, refunds, net revenue, cash collected, margin and expenses; gross
sales by month; receivables aging; top customers; and breakdowns by region,
category and department. Each measure is defined at the top of the file.
Compare dashboards against it.

## Loading or reloading the data

The databases only run their init scripts when their data volume is empty. To
load the company into an existing setup, remove the two database volumes and
start again. Your overlay (confirmed links, labels) and drift baselines are on
a separate volume and are kept.

```
docker compose down
docker volume rm schema-to-entity_postgres_data schema-to-entity_mysql_data
docker compose up --build -d
```

If `docker volume rm` says a volume doesn't exist, run `docker volume ls` and
use the names ending in `_postgres_data` and `_mysql_data`; the prefix is your
folder name. The first start takes a minute or two while MySQL loads.

The sources get fresh drift baselines on their first check. The older toy
tables (`db/init/01-schema.sql`, `02-billing.sql`) are still created but are no
longer configured as sources.

## Regenerating

The SQL files and the answer key are generated; edit the script, not them:

```
python3 db/seed/generate_company.py
```

It writes `db/init/10-company.sql`, `db/mysql-init/01-accounting.sql` and
`answer-key.md`. A fixed random seed keeps the output identical between runs.
