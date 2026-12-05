#!/usr/bin/env python3
"""Generate the "Harbor Supply Co." demo company.

A fictional wholesale supplier with two years of history, spread over three
sources so cross-database questions get a real test:

  sales       (Postgres schema)  customers, products, orders, order_items
  operations  (Postgres schema)  departments, employees, expenses
  accounting  (MySQL database)   invoices, payments, refunds

The output is deterministic (fixed random seed and a fixed "as of" date), so a
rebuild always produces the same rows and the answer key stays correct.

Run from the repository root:

    python3 db/seed/generate_company.py

It writes:
  db/init/10-company.sql            Postgres: sales + operations schemas
  db/mysql-init/01-accounting.sql   MySQL: accounting database
  db/seed/answer-key.md             correct totals to check dashboards against
"""

from __future__ import annotations

import random
from collections import defaultdict
from dataclasses import dataclass, field
from datetime import date, timedelta
from decimal import ROUND_HALF_UP, Decimal
from pathlib import Path

SEED = 20261204
AS_OF = date(2026, 11, 30)          # data ends here; overdue is judged on this day
START = date(2025, 1, 1)
ROOT = Path(__file__).resolve().parents[2]

rng = random.Random(SEED)
CENT = Decimal("0.01")


def money(value: float | Decimal) -> Decimal:
    return Decimal(str(value)).quantize(CENT, rounding=ROUND_HALF_UP)


def month_starts(start: date, end: date):
    current = date(start.year, start.month, 1)
    while current <= end:
        yield current
        current = date(current.year + (current.month == 12), current.month % 12 + 1, 1)


def days_in_month(month: date) -> int:
    following = date(month.year + (month.month == 12), month.month % 12 + 1, 1)
    return (following - month).days


# ---------------------------------------------------------------------------
# Operations: departments and employees (no salaries on purpose)
# ---------------------------------------------------------------------------

DEPARTMENTS = ["Sales", "Operations", "Warehouse", "Finance", "Marketing", "IT"]
REGIONS = ["Northeast", "Southeast", "Midwest", "Southwest", "West"]
REGION_STATES = {
    "Northeast": ["NY", "MA", "PA", "NJ", "CT"],
    "Southeast": ["FL", "GA", "NC", "VA", "MD"],
    "Midwest": ["IL", "OH", "MI", "MN", "WI"],
    "Southwest": ["TX", "AZ", "NM", "OK", "NV"],
    "West": ["CA", "WA", "OR", "CO", "UT"],
}
FIRST = ["Alex", "Jordan", "Taylor", "Morgan", "Casey", "Riley", "Jamie", "Avery", "Quinn", "Drew",
         "Cameron", "Reese", "Skyler", "Parker", "Rowan", "Hayden", "Emerson", "Finley", "Logan", "Sage"]
LAST = ["Rivera", "Chen", "Patel", "Okafor", "Novak", "Silva", "Kim", "Haddad", "Larsen", "Moreau",
        "Brooks", "Nakamura", "Duarte", "Schultz", "Ibrahim", "Kowalski", "Reyes", "Lindqvist", "Osei", "Varga"]
TITLES = {
    "Sales": ["Account Executive", "Sales Manager"],
    "Operations": ["Operations Analyst", "Operations Manager"],
    "Warehouse": ["Warehouse Associate", "Shift Lead"],
    "Finance": ["Accountant", "Controller"],
    "Marketing": ["Marketing Specialist", "Marketing Manager"],
    "IT": ["Systems Engineer", "IT Manager"],
}
HEADCOUNT = {"Sales": 12, "Operations": 8, "Warehouse": 20, "Finance": 5, "Marketing": 6, "IT": 5}

departments = [{"id": i + 1, "name": name} for i, name in enumerate(DEPARTMENTS)]
dept_id = {d["name"]: d["id"] for d in departments}

employees = []
for dept in DEPARTMENTS:
    for n in range(HEADCOUNT[dept]):
        employees.append({
            "id": len(employees) + 1,
            "department_id": dept_id[dept],
            "full_name": f"{rng.choice(FIRST)} {rng.choice(LAST)}",
            "title": TITLES[dept][1 if n == 0 else 0],
            "hire_date": date(2018, 1, 1) + timedelta(days=rng.randint(0, 2400)),
            "region": REGIONS[n % len(REGIONS)] if dept == "Sales" else rng.choice(REGIONS),
        })
sales_reps = [e for e in employees if e["department_id"] == dept_id["Sales"]]

# ---------------------------------------------------------------------------
# Sales: products and customers
# ---------------------------------------------------------------------------

CATEGORIES = {
    "Packaging": (4, 60), "Janitorial": (6, 90), "Safety": (8, 150), "Office": (3, 80),
    "Breakroom": (5, 70), "Tools": (15, 400), "Electrical": (10, 300), "Shipping": (12, 250),
}
NOUNS = {
    "Packaging": ["Box", "Tape", "Mailer", "Bubble Wrap", "Stretch Film"],
    "Janitorial": ["Cleaner", "Trash Liner", "Mop", "Paper Towel", "Hand Soap"],
    "Safety": ["Gloves", "Safety Glasses", "Hi-Vis Vest", "Hard Hat", "First Aid Kit"],
    "Office": ["Copy Paper", "Pens", "Folders", "Toner", "Notebook"],
    "Breakroom": ["Coffee", "Cups", "Water", "Snacks", "Plates"],
    "Tools": ["Drill", "Wrench Set", "Ladder", "Utility Knife", "Tool Cart"],
    "Electrical": ["Extension Cord", "LED Bulb", "Surge Protector", "Battery Pack", "Work Light"],
    "Shipping": ["Pallet", "Label Printer", "Scale", "Dolly", "Strapping Kit"],
}
products = []
for category, (low, high) in CATEGORIES.items():
    for noun in NOUNS[category]:
        for grade in ("Standard", "Pro", "Bulk"):
            price = money(rng.uniform(low, high) * {"Standard": 1, "Pro": 1.6, "Bulk": 3.2}[grade])
            products.append({
                "id": len(products) + 1,
                "sku": f"{category[:3].upper()}-{len(products) + 1:04d}",
                "name": f"{noun} {grade}",
                "category": category,
                "unit_price": price,
                "unit_cost": money(price * Decimal(str(rng.uniform(0.55, 0.75)))),
                "active": rng.random() > 0.05,
            })
product_weights = [rng.paretovariate(1.4) for _ in products]

INDUSTRIES = ["Healthcare", "Education", "Manufacturing", "Hospitality", "Retail", "Logistics", "Government", "Construction"]
SEGMENTS = [("small", 0.62, 1.0), ("mid", 0.30, 3.5), ("enterprise", 0.08, 12.0)]
NAME_A = ["Blue", "North", "Summit", "Harbor", "Pine", "Iron", "Bright", "Cedar", "Golden", "River",
          "Stone", "Maple", "Silver", "Eagle", "Oak", "Lake", "Prairie", "Coastal", "Granite", "Willow"]
NAME_B = ["Medical", "Academy", "Foods", "Logistics", "Builders", "Hotels", "Labs", "Market",
          "Works", "Clinic", "Systems", "Supply", "Partners", "Services", "Group", "Industries"]
NAME_C = ["Inc", "LLC", "Co", "Corp", "Group"]

customers = []
used_names = set()
while len(customers) < 400:
    name = f"{rng.choice(NAME_A)} {rng.choice(NAME_B)} {rng.choice(NAME_C)}"
    if name in used_names:
        continue
    used_names.add(name)
    roll, segment, weight = rng.random(), "small", 1.0
    cumulative = 0.0
    for seg, share, w in SEGMENTS:
        cumulative += share
        if roll <= cumulative:
            segment, weight = seg, w
            break
    region = rng.choice(REGIONS)
    rep = rng.choice([r for r in sales_reps if r["region"] == region] or sales_reps)
    signup = date(2022, 6, 1) + timedelta(days=rng.randint(0, (date(2026, 9, 30) - date(2022, 6, 1)).days))
    customers.append({
        "id": len(customers) + 1,
        "name": name,
        "industry": rng.choice(INDUSTRIES),
        "segment": segment,
        "region": region,
        "state": rng.choice(REGION_STATES[region]),
        "signup_date": signup,
        "sales_rep_id": rep["id"],
        "weight": weight * rng.uniform(0.5, 1.5),
    })

# ---------------------------------------------------------------------------
# Orders and order items (Jan 2025 .. AS_OF), growth + seasonality
# ---------------------------------------------------------------------------

SEASON = {1: 0.82, 2: 0.86, 3: 1.0, 4: 1.02, 5: 1.05, 6: 0.95, 7: 0.9, 8: 0.96, 9: 1.08, 10: 1.12, 11: 1.18, 12: 1.25}
CHANNELS = [("online", 0.55), ("phone", 0.25), ("field", 0.20)]

orders, order_items = [], []
for month_index, month in enumerate(month_starts(START, AS_OF)):
    count = int(330 * (1.018 ** month_index) * SEASON[month.month] * rng.uniform(0.95, 1.05))
    last_day = min(days_in_month(month), (AS_OF - month).days + 1)
    active = [c for c in customers if c["signup_date"] <= month + timedelta(days=last_day - 1)]
    weights = [c["weight"] for c in active]
    for _ in range(count):
        customer = rng.choices(active, weights)[0]
        day = month + timedelta(days=rng.randint(0, last_day - 1))
        if day < customer["signup_date"]:
            day = customer["signup_date"]
        roll = rng.random()
        status = "cancelled" if roll < 0.05 else "returned" if roll < 0.08 else "completed"
        channel = rng.choices([c for c, _ in CHANNELS], [w for _, w in CHANNELS])[0]
        order = {"id": len(orders) + 1, "customer_id": customer["id"], "order_date": day,
                 "status": status, "channel": channel, "total": Decimal("0.00")}
        lines = rng.randint(1, 4) + (2 if customer["segment"] == "enterprise" else 0)
        for product in rng.sample(rng.choices(products, product_weights, k=lines * 2), k=lines):
            quantity = rng.randint(1, 6) * (3 if customer["segment"] == "enterprise" else 2 if customer["segment"] == "mid" else 1)
            discount = Decimal(rng.choice(["0", "0", "0", "0.05", "0.10"])) + (Decimal("0.05") if customer["segment"] == "enterprise" else 0)
            line_total = money(product["unit_price"] * quantity * (1 - discount))
            order_items.append({"id": len(order_items) + 1, "order_id": order["id"], "product_id": product["id"],
                                "quantity": quantity, "unit_price": product["unit_price"], "discount_pct": discount,
                                "line_total": line_total, "unit_cost": product["unit_cost"]})
            order["total"] += line_total
        orders.append(order)
orders.sort(key=lambda o: (o["order_date"], o["id"]))

# ---------------------------------------------------------------------------
# Accounting: invoices, payments, refunds
# ---------------------------------------------------------------------------

customer_by_id = {c["id"]: c for c in customers}
invoices, payments, refunds = [], [], []
slow_payers = {c["id"] for c in customers if rng.random() < 0.10}
for order in sorted(orders, key=lambda o: o["id"]):
    if order["status"] == "cancelled":
        continue
    customer = customer_by_id[order["customer_id"]]
    invoice_date = order["order_date"] + timedelta(days=rng.randint(0, 2))
    if invoice_date > AS_OF:
        invoice_date = AS_OF
    terms = 45 if customer["segment"] == "enterprise" else 30
    invoice = {"id": len(invoices) + 1, "order_id": order["id"], "customer_id": order["customer_id"],
               "invoice_date": invoice_date, "due_date": invoice_date + timedelta(days=terms),
               "amount": order["total"], "status": "open"}
    invoices.append(invoice)
    if rng.random() < 0.01:
        invoice["status"] = "void"
        continue
    delay = rng.randint(20, 120) if customer["id"] in slow_payers else rng.randint(3, terms + 10)
    paid_date = invoice_date + timedelta(days=delay)
    if paid_date <= AS_OF:
        payments.append({"id": len(payments) + 1, "invoice_id": invoice["id"], "paid_date": paid_date,
                         "amount": invoice["amount"], "method": rng.choice(["ach", "ach", "card", "check", "wire"])})
        invoice["status"] = "paid"
        refund_amount, reason = None, None
        if order["status"] == "returned":
            refund_amount, reason = invoice["amount"], "returned"
        elif rng.random() < 0.02:
            refund_amount, reason = money(invoice["amount"] * Decimal(str(rng.uniform(0.1, 0.4)))), rng.choice(["damaged", "pricing error", "short shipment"])
        if refund_amount is not None:
            refund_date = paid_date + timedelta(days=rng.randint(2, 20))
            if refund_date <= AS_OF:
                refunds.append({"id": len(refunds) + 1, "invoice_id": invoice["id"], "refund_date": refund_date,
                                "amount": refund_amount, "reason": reason})
    elif invoice["due_date"] < AS_OF:
        invoice["status"] = "overdue"

# ---------------------------------------------------------------------------
# Operations: expenses
# ---------------------------------------------------------------------------

EXPENSE_CATEGORIES = {
    "Sales": [("Travel", 400, 2500), ("Meals", 60, 400), ("Software", 200, 1500)],
    "Operations": [("Software", 300, 3000), ("Consulting", 1500, 9000)],
    "Warehouse": [("Equipment", 500, 8000), ("Maintenance", 200, 3000), ("Utilities", 2500, 6000)],
    "Finance": [("Software", 300, 2000), ("Professional Fees", 1500, 7000)],
    "Marketing": [("Advertising", 1000, 12000), ("Events", 800, 6000), ("Software", 200, 1200)],
    "IT": [("Software", 500, 5000), ("Hardware", 800, 7000), ("Cloud Hosting", 2000, 5000)],
}
VENDORS = ["Acme Travel", "CloudCore", "Metro Utilities", "BrightAds", "Peak Consulting", "TechDepot",
           "FleetFix", "SoftServe Licensing", "Summit Events", "Ledger Partners"]
expenses = []
for month in month_starts(START, AS_OF):
    last_day = min(days_in_month(month), (AS_OF - month).days + 1)
    for dept in DEPARTMENTS:
        staff = [e for e in employees if e["department_id"] == dept_id[dept]]
        for _ in range(rng.randint(12, 24)):
            category, low, high = rng.choice(EXPENSE_CATEGORIES[dept])
            roll = rng.random()
            expenses.append({
                "id": len(expenses) + 1, "department_id": dept_id[dept],
                "employee_id": rng.choice(staff)["id"] if category in ("Travel", "Meals") else None,
                "expense_date": month + timedelta(days=rng.randint(0, last_day - 1)),
                "category": category, "vendor": rng.choice(VENDORS),
                "amount": money(rng.uniform(low, high)),
                "status": "rejected" if roll < 0.03 else "pending" if roll < 0.10 else "approved",
            })

# ---------------------------------------------------------------------------
# SQL writers
# ---------------------------------------------------------------------------


def sql_value(value) -> str:
    if value is None:
        return "NULL"
    if isinstance(value, bool):
        return "TRUE" if value else "FALSE"
    if isinstance(value, (int, Decimal)):
        return str(value)
    if isinstance(value, date):
        return f"'{value.isoformat()}'"
    return "'" + str(value).replace("'", "''") + "'"


def inserts(table: str, columns: list[str], rows: list[dict], batch: int = 500) -> str:
    out = []
    for start in range(0, len(rows), batch):
        chunk = rows[start:start + batch]
        values = ",\n".join("(" + ", ".join(sql_value(row[c]) for c in columns) + ")" for row in chunk)
        out.append(f"INSERT INTO {table} ({', '.join(columns)}) VALUES\n{values};\n")
    return "\n".join(out)


HEADER = """-- GENERATED by db/seed/generate_company.py -- do not edit by hand.
-- Harbor Supply Co., a fictional wholesale supplier (Jan 2025 - {as_of}).
-- Init scripts only run on an empty data directory; see db/seed/README.md.
"""

pg = [HEADER.format(as_of=AS_OF), """
CREATE SCHEMA operations;

CREATE TABLE operations.departments (
    id INTEGER PRIMARY KEY,
    name VARCHAR(60) NOT NULL UNIQUE
);

CREATE TABLE operations.employees (
    id INTEGER PRIMARY KEY,
    department_id INTEGER NOT NULL REFERENCES operations.departments(id),
    full_name VARCHAR(120) NOT NULL,
    title VARCHAR(80) NOT NULL,
    hire_date DATE NOT NULL,
    region VARCHAR(30) NOT NULL
);

CREATE TABLE operations.expenses (
    id INTEGER PRIMARY KEY,
    department_id INTEGER NOT NULL REFERENCES operations.departments(id),
    employee_id INTEGER REFERENCES operations.employees(id),
    expense_date DATE NOT NULL,
    category VARCHAR(40) NOT NULL,
    vendor VARCHAR(80) NOT NULL,
    amount NUMERIC(12, 2) NOT NULL,
    status VARCHAR(12) NOT NULL CHECK (status IN ('approved', 'pending', 'rejected'))
);

CREATE SCHEMA sales;

CREATE TABLE sales.customers (
    id INTEGER PRIMARY KEY,
    name VARCHAR(120) NOT NULL,
    industry VARCHAR(40) NOT NULL,
    segment VARCHAR(12) NOT NULL CHECK (segment IN ('small', 'mid', 'enterprise')),
    region VARCHAR(30) NOT NULL,
    state CHAR(2) NOT NULL,
    signup_date DATE NOT NULL,
    -- Points at operations.employees.id in another source: no foreign key is
    -- possible, and the name does not match, so link it manually in the console.
    sales_rep_id INTEGER NOT NULL
);

CREATE TABLE sales.products (
    id INTEGER PRIMARY KEY,
    sku VARCHAR(20) NOT NULL UNIQUE,
    name VARCHAR(120) NOT NULL,
    category VARCHAR(40) NOT NULL,
    unit_price NUMERIC(10, 2) NOT NULL,
    unit_cost NUMERIC(10, 2) NOT NULL,
    active BOOLEAN NOT NULL
);

CREATE TABLE sales.orders (
    id INTEGER PRIMARY KEY,
    customer_id INTEGER NOT NULL REFERENCES sales.customers(id),
    order_date DATE NOT NULL,
    status VARCHAR(12) NOT NULL CHECK (status IN ('completed', 'cancelled', 'returned')),
    channel VARCHAR(12) NOT NULL
);

CREATE TABLE sales.order_items (
    id INTEGER PRIMARY KEY,
    order_id INTEGER NOT NULL REFERENCES sales.orders(id),
    product_id INTEGER NOT NULL REFERENCES sales.products(id),
    quantity INTEGER NOT NULL,
    unit_price NUMERIC(10, 2) NOT NULL,
    discount_pct NUMERIC(4, 2) NOT NULL,
    line_total NUMERIC(12, 2) NOT NULL
);

CREATE INDEX orders_date_idx ON sales.orders(order_date);
CREATE INDEX order_items_order_idx ON sales.order_items(order_id);
CREATE INDEX expenses_date_idx ON operations.expenses(expense_date);
"""]
pg.append(inserts("operations.departments", ["id", "name"], departments))
pg.append(inserts("operations.employees", ["id", "department_id", "full_name", "title", "hire_date", "region"], employees))
pg.append(inserts("operations.expenses", ["id", "department_id", "employee_id", "expense_date", "category", "vendor", "amount", "status"],
                  sorted(expenses, key=lambda e: e["id"])))
pg.append(inserts("sales.customers", ["id", "name", "industry", "segment", "region", "state", "signup_date", "sales_rep_id"], customers))
pg.append(inserts("sales.products", ["id", "sku", "name", "category", "unit_price", "unit_cost", "active"], products))
pg.append(inserts("sales.orders", ["id", "customer_id", "order_date", "status", "channel"], sorted(orders, key=lambda o: o["id"])))
pg.append(inserts("sales.order_items", ["id", "order_id", "product_id", "quantity", "unit_price", "discount_pct", "line_total"], order_items))

my = [HEADER.format(as_of=AS_OF), """
-- Runs inside the MySQL container on first start. The database itself
-- (accounting) is created by MYSQL_DATABASE in docker-compose.yml.
USE accounting;

CREATE TABLE invoices (
    id INT PRIMARY KEY,
    -- order_id and customer_id point at the sales source (Postgres); the graph
    -- proposes these links because the names match sales.orders / sales.customers.
    order_id INT NOT NULL,
    customer_id INT NOT NULL,
    invoice_date DATE NOT NULL,
    due_date DATE NOT NULL,
    amount DECIMAL(12, 2) NOT NULL,
    status VARCHAR(12) NOT NULL
) ENGINE=InnoDB;

CREATE TABLE payments (
    id INT PRIMARY KEY,
    invoice_id INT NOT NULL,
    paid_date DATE NOT NULL,
    amount DECIMAL(12, 2) NOT NULL,
    method VARCHAR(12) NOT NULL,
    CONSTRAINT payments_invoice_fk FOREIGN KEY (invoice_id) REFERENCES invoices(id)
) ENGINE=InnoDB;

CREATE TABLE refunds (
    id INT PRIMARY KEY,
    invoice_id INT NOT NULL,
    refund_date DATE NOT NULL,
    amount DECIMAL(12, 2) NOT NULL,
    reason VARCHAR(40) NOT NULL,
    CONSTRAINT refunds_invoice_fk FOREIGN KEY (invoice_id) REFERENCES invoices(id)
) ENGINE=InnoDB;

CREATE INDEX invoices_date_idx ON invoices(invoice_date);
CREATE INDEX invoices_customer_idx ON invoices(customer_id);

-- Read-only account used by Schema to Entity.
CREATE USER IF NOT EXISTS 'accounting_reader'@'%' IDENTIFIED BY 'accounting_reader_password';
GRANT SELECT ON accounting.* TO 'accounting_reader'@'%';
FLUSH PRIVILEGES;
"""]
my.append(inserts("invoices", ["id", "order_id", "customer_id", "invoice_date", "due_date", "amount", "status"], invoices))
my.append(inserts("payments", ["id", "invoice_id", "paid_date", "amount", "method"], payments))
my.append(inserts("refunds", ["id", "invoice_id", "refund_date", "amount", "reason"], refunds))

(ROOT / "db/init/10-company.sql").write_text("\n".join(pg))
(ROOT / "db/mysql-init").mkdir(exist_ok=True)
(ROOT / "db/mysql-init/01-accounting.sql").write_text("\n".join(my))

# ---------------------------------------------------------------------------
# Answer key
# ---------------------------------------------------------------------------

def fmt(value: Decimal) -> str:
    return f"${value:,.2f}"


order_by_id = {o["id"]: o for o in orders}
gross = defaultdict(Decimal)            # completed + returned order line totals, by order year
gross_month = defaultdict(Decimal)
margin = defaultdict(Decimal)
category_2025 = defaultdict(Decimal)
for item in order_items:
    order = order_by_id[item["order_id"]]
    if order["status"] == "cancelled":
        continue
    year = order["order_date"].year
    gross[year] += item["line_total"]
    gross_month[order["order_date"].strftime("%Y-%m")] += item["line_total"]
    margin[year] += item["line_total"] - item["unit_cost"] * item["quantity"]
    if year == 2025:
        category_2025[products[item["product_id"] - 1]["category"]] += item["line_total"]

invoiced = defaultdict(Decimal)
for inv in invoices:
    if inv["status"] != "void":
        invoiced[inv["invoice_date"].year] += inv["amount"]
refunded = defaultdict(Decimal)
for ref in refunds:
    refunded[ref["refund_date"].year] += ref["amount"]
collected = defaultdict(Decimal)
for pay in payments:
    collected[pay["paid_date"].year] += pay["amount"]

overdue = [i for i in invoices if i["status"] == "overdue"]
open_ = [i for i in invoices if i["status"] == "open"]
aging = defaultdict(lambda: [0, Decimal("0")])
for inv in overdue:
    late = (AS_OF - inv["due_date"]).days
    bucket = "1-30 days" if late <= 30 else "31-60 days" if late <= 60 else "61-90 days" if late <= 90 else "90+ days"
    aging[bucket][0] += 1
    aging[bucket][1] += inv["amount"]

customer_2025 = defaultdict(Decimal)
region_2025 = defaultdict(Decimal)
for inv in invoices:
    if inv["status"] != "void" and inv["invoice_date"].year == 2025:
        customer_2025[inv["customer_id"]] += inv["amount"]
        region_2025[customer_by_id[inv["customer_id"]]["region"]] += inv["amount"]

expense_2025 = defaultdict(Decimal)
expense_total = defaultdict(Decimal)
for exp in expenses:
    if exp["status"] == "approved":
        expense_total[exp["expense_date"].year] += exp["amount"]
        if exp["expense_date"].year == 2025:
            expense_2025[DEPARTMENTS[exp["department_id"] - 1]] += exp["amount"]

status_count = defaultdict(int)
for o in orders:
    status_count[o["status"]] += 1

lines = [f"""# Harbor Supply Co. answer key

Generated by `db/seed/generate_company.py` (seed {SEED}). Data runs from
{START} to {AS_OF}; "overdue" and "open" are as of {AS_OF}. Use these numbers
to check whether a generated dashboard is **right**, not just plausible.

Definitions matter, and they are where an LLM most often goes wrong:

- **Gross sales**: order line totals (`sales.order_items.line_total`) for orders
  that were not cancelled, by order date.
- **Invoiced**: `accounting.invoices.amount` excluding `void`, by invoice date.
- **Refunds**: `accounting.refunds.amount`, by refund date.
- **Net revenue**: invoiced minus refunds.
- **Cash collected**: `accounting.payments.amount`, by paid date.
- **Gross margin**: gross sales minus `quantity * products.unit_cost`.
- **Expenses**: `operations.expenses.amount` with status `approved`.

## Row counts

| Table | Rows |
|---|---:|
| sales.customers | {len(customers)} |
| sales.products | {len(products)} |
| sales.orders | {len(orders)} |
| sales.order_items | {len(order_items)} |
| accounting.invoices | {len(invoices)} |
| accounting.payments | {len(payments)} |
| accounting.refunds | {len(refunds)} |
| operations.departments | {len(departments)} |
| operations.employees | {len(employees)} |
| operations.expenses | {len(expenses)} |

Orders by status: completed {status_count['completed']}, returned {status_count['returned']}, cancelled {status_count['cancelled']}.

## Yearly totals

| Measure | 2025 | 2026 (to {AS_OF}) |
|---|---:|---:|
| Gross sales | {fmt(gross[2025])} | {fmt(gross[2026])} |
| Gross margin | {fmt(margin[2025])} | {fmt(margin[2026])} |
| Invoiced | {fmt(invoiced[2025])} | {fmt(invoiced[2026])} |
| Refunds | {fmt(refunded[2025])} | {fmt(refunded[2026])} |
| Net revenue | {fmt(invoiced[2025] - refunded[2025])} | {fmt(invoiced[2026] - refunded[2026])} |
| Cash collected | {fmt(collected[2025])} | {fmt(collected[2026])} |
| Approved expenses | {fmt(expense_total[2025])} | {fmt(expense_total[2026])} |

## Gross sales by month

| Month | Gross sales |
|---|---:|
"""]
for month in sorted(gross_month):
    lines.append(f"| {month} | {fmt(gross_month[month])} |\n")
lines.append(f"""
## Receivables as of {AS_OF}

Open (not yet due): {len(open_)} invoices, {fmt(sum((i['amount'] for i in open_), Decimal('0')))}.
Overdue: {len(overdue)} invoices, {fmt(sum((i['amount'] for i in overdue), Decimal('0')))}.

| Days past due | Invoices | Amount |
|---|---:|---:|
""")
for bucket in ["1-30 days", "31-60 days", "61-90 days", "90+ days"]:
    lines.append(f"| {bucket} | {aging[bucket][0]} | {fmt(aging[bucket][1])} |\n")
lines.append("\n## Top 5 customers by 2025 invoiced amount\n\n| Customer | Segment | Region | Invoiced 2025 |\n|---|---|---|---:|\n")
for cid, amount in sorted(customer_2025.items(), key=lambda kv: -kv[1])[:5]:
    c = customer_by_id[cid]
    lines.append(f"| {c['name']} (id {cid}) | {c['segment']} | {c['region']} | {fmt(amount)} |\n")
lines.append("\n## 2025 invoiced by customer region (cross-database: accounting + sales)\n\n| Region | Invoiced 2025 |\n|---|---:|\n")
for region, amount in sorted(region_2025.items(), key=lambda kv: -kv[1]):
    lines.append(f"| {region} | {fmt(amount)} |\n")
lines.append("\n## 2025 gross sales by product category\n\n| Category | Gross sales 2025 |\n|---|---:|\n")
for category, amount in sorted(category_2025.items(), key=lambda kv: -kv[1]):
    lines.append(f"| {category} | {fmt(amount)} |\n")
lines.append("\n## 2025 approved expenses by department\n\n| Department | Expenses 2025 |\n|---|---:|\n")
for dept, amount in sorted(expense_2025.items(), key=lambda kv: -kv[1]):
    lines.append(f"| {dept} | {fmt(amount)} |\n")
(ROOT / "db/seed/answer-key.md").write_text("".join(lines))

print(f"customers={len(customers)} products={len(products)} orders={len(orders)} items={len(order_items)} "
      f"invoices={len(invoices)} payments={len(payments)} refunds={len(refunds)} expenses={len(expenses)}")
