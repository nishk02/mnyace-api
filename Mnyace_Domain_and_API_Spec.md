# MnyAce — Domain Model & API Contract Specification
**Version:** 1.5.0  
**Derived from:** Figma screens (39 pages), Excel cashflow template (FY24-25), User journey map  
**Purpose:** Complete build specification, revised alongside the Java code as it's built  
**Architecture:** Modular monolith · Spring Boot 3 · SQLite · Financial year April–March

### Changelog
| Version | Change |
|---|---|
| 1.0.0 | Initial specification |
| 1.1.0 | Removed income profiling wizard. Income tracked naturally via transactions. Simplified UserProfile to preferences only. Removed OtherIncome entity. |
| 1.2.0 | Backend MVP complete. Analytics finalised (mode/anchor query model). PlannedAmount module deferred to Phase 2. Onboarding step 2 (planned amounts) hardcoded false. Transaction backdating warning (BR-13) added. All implemented modules documented accurately. |
| 1.3.0 | Transactions API hardened (pagination, sort, flowType filter, PUT scope, smart-skip month navigation, available-periods picker); TRANSFER/goal reversal made fully symmetric; three new business rules (BR-15/16/17); Accounts gained `goalLinked`; Categories gained `isInternal`; Dashboard `balancePercentage`/`savedThisMonth` corrected. Full breakdown below. |
| 1.4.0 | Onboarding is now invite-only (BR-18). `POST /auth/signup` removed; `ADMIN` invites a `MEMBER` by email, who verifies via a 6-digit OTP before their `User` is created. |
| 1.5.0 | Goal allocation ledger added, covering both trigger points of the original regression: a withdrawal TRANSFER drawing from a goal-linked account beyond its free balance (BR-19), and a downward `PUT /accounts/{id}` balance correction that drops below the account's earmarked total (BR-20) — both now record *which* goal(s) absorb the change, via a new `transaction_goal_allocations` table, instead of assuming one goal per account. Full breakdown below. |

<details>
<summary><strong>1.3.0 detailed changes</strong> (click to expand)</summary>

**`GET /transactions`**
- Paginated (`page`/`size`, default `size=100`, capped at 200); `sort` uses Spring Data's `property,direction` convention, repeatable for multi-field sort — not a separate `direction` param.
- Month-navigation hints `previousPeriod`/`nextPeriod` added for calendar- and FY-filtered requests — resolve to the *nearest period with data*, not just the adjacent one, so a backdated entry several months back stays reachable even through empty months in between (originally shipped as booleans `hasPreviousMonthData`/`hasNextMonthData`, later replaced once backdating exposed the adjacent-only gap).
- New `flowType=INCOME|EXPENSE` filter, composes with either period filter.
- New `GET /transactions/available-periods`: years + months-per-year with any data, calendar lens only, powering a year-based month picker as a companion to (not a replacement for) the smart-skip arrows above.

**`PUT /transactions/{id}`**
- Scope clarified: corrects `amount`, `category`, `date`, `notes` (non-SETTLEMENT only) — never `type`, `accountId`, `toAccountId`, `toGoalId`.

**TRANSFER / goal correctness**
- BR-03/BR-05: TRANSFER reversal made symmetric across source *and* destination account, on both PUT and DELETE (previously only source was reversed).
- BR-07: goal-progress reversal wired into PUT amount corrections; progress now also decreases on withdrawal (TRANSFER whose source account is goal-linked), not just increases on arrival.
- `to_account_id` now always stored for a TRANSFER regardless of direct-account vs. goal destination; `transactions` `CHECK` constraint relaxed to match.
- **New BR-15:** `POST /transactions` rejects a TRANSFER whose destination resolves to the same account as the source.
- **New BR-16:** `POST`/`PUT /transactions` reject a future-dated `date` (`400`, hard block — unlike BR-13's backdating warning), since balance effects apply immediately and a future date would understate `currentBalance` today. Forecasting noted as a separate, deferred §11 concept built on `PlannedAmount`, not future-dated `Transaction` rows.

**Accounts**
- `GET /accounts` and `GET /accounts/{id}` gained a response-only `goalLinked` flag (batch-resolved to avoid N+1), driving the piggy-bank icon.

**Categories**
- `isInternal` added (new seed row `cat-35 Opening Balance`); excluded from `GET /categories`, rejected identically to a nonexistent category by `POST`/`PUT /transactions` (no distinguishing error, per BR-14's enumeration-safety precedent) — **new BR-17**.
- BR-01's opening-balance `SETTLEMENT` now uses this category instead of sharing `Adjustment` (`cat-02`) with BR-02 — distinguishable by category, not by parsing `notes` text.
- BR-02's adjustment `notes` amounts normalized (`stripTrailingZeros().toPlainString()`) so old/new never show mismatched decimal precision.

**Dashboard**
- `balancePercentage` documented as a deliberate solvency/safety-margin indicator (not a bounded monthly-depletion gauge); display bands (>30% healthy, 20–30% caution, ≤20% low) traced to the Excel template's conditional formatting.
- Formula extended to add this month's `Opening Balance`-categorized `SETTLEMENT` sum to the denominator (fixes a false `0%`/"critically low" reading on onboarding day); now returns `null`, not `0`, when the denominator is zero.
- `savedThisMonth` fixed to sum only `TRANSFER` rows with `toGoalId` set — a plain account-to-account transfer no longer counts as savings.

</details>

<details>
<summary><strong>1.5.0 detailed changes</strong> (click to expand)</summary>

**Why this was needed:** a goal-linked account is protected from direct expenses (BR-12), so the only way to spend down a goal-linked balance is a `TRANSFER` withdrawal. Before this change, a withdrawal's effect on `Goal.currentProgress` was inferred implicitly — and once an account could back *more than one* active goal, there was no way to know which goal(s) a withdrawal should draw down, and a later balance/amount correction had no memory of what a previous edit had decided. `GoalRepository.findByAccountIdAndActiveTrueAndStatusNot` returning a singular `Optional<Goal>` for the withdrawal path would have thrown `IncorrectResultSizeDataAccessException` the moment two active goals shared an account.

**New concept — free balance:** `account.currentBalance − Σ(currentProgress of that account's active, non-completed goals)`. This is the portion of a goal-linked account's balance that is *not* currently earmarked for any goal — a withdrawal transfer can always draw from free balance without needing to touch any goal, and only needs an explicit goal allocation when the amount exceeds it.

**New table — `transaction_goal_allocations`:** a proper one-to-many child ledger, `{transactionId, goalId, amount}` per goal a withdrawal transfer drew from. Deliberately separate from the existing singular `to_goal_id` column, which remains exactly what it always was — the *arrival*-side tag for a TRANSFER crediting a single goal (BR-07's "arriving" case). `to_goal_id` and this new table are never both populated on the same transaction: one is for crediting a goal, the other for debiting one or more.

**`POST /transactions` (TRANSFER, withdrawal from a goal-linked account):**
- New optional `goalAllocations: [{ goalId, amount }]` field. If omitted or the amount fits entirely within free balance, no allocation is recorded. If the amount exceeds free balance and no allocation is supplied, `400` with a structured payload (`freeBalance`, `shortfall`, `availableGoals`) instead of a bare message — see below.
- Guard: the sum of `goalAllocations` amounts cannot exceed the transaction amount; the remaining, unallocated portion must fit within free balance.

**`PUT /transactions/{id}` (same account/transaction, amount changed):**
Reconciles the existing allocation against the new amount in four tiers, tried in order:
1. An explicit `goalAllocations` in the request always wins, fully replacing whatever was recorded before (never merged with it).
2. Otherwise, if the prior allocation still validates against the new amount (its total doesn't exceed the new amount, and the unallocated remainder still fits free balance), it is kept unchanged — even if the new amount is larger, with the extra funded from free balance.
3. Otherwise, if the new amount on its own fits entirely within free balance, the prior allocation is dropped to empty and an `info` message is returned explaining that the goal money was released — since the new amount needs no goal help at all, keeping a stale allocation would misrepresent the transaction.
4. Otherwise (the prior allocation no longer fits, and free balance alone still isn't enough), the request is rejected with the same structured shortfall payload as create (see below).

**Deliberate bookkeeping principle:** the system never silently redistributes or reinterprets a user's earmarked goal money without either an explicit instruction (tier 1) or the allocation becoming provably unnecessary (tier 3). It never guesses which goal(s) to draw from when genuine ambiguity exists (tier 4 always asks, never assumes).

**Structured insufficient-balance error:** `ApiException`/`ApiResponse.ApiError` gained a generic `details: Object` field (kept generic so `shared.exception` never depends on a domain module, preserving the modular-monolith dependency direction). For a withdrawal that can't be covered by free balance alone with no allocation supplied, `details` carries:
```json
{
  "freeBalance": 93000,
  "shortfall": 107000,
  "availableGoals": [
    { "goalId": "uuid", "goalName": "Emergency Fund", "currentProgress": 20000 },
    { "goalId": "uuid", "goalName": "Vacation", "currentProgress": 35000 }
  ]
}
```
This lets the client render "choose which goal(s) to draw the rest from" directly from the error, without a second round trip. When a goal-level (not account-level) guard fires instead — an individual allocation exceeding what a specific goal can supply or absorb — the error stays a plain message, since that failure isn't the "let the user choose" case.

**Two ceilings, not one — `GoalAllocationService.requireSufficientFreeBalance`:** the shared guard behind create, edit tier 4, and (in its own shape, below) balance correction. A requested amount is checked against two thresholds in order:
1. **Hard ceiling — `amount > account.currentBalance`:** the money doesn't exist in the account at all, full stop. No allocation choice changes that, so this is a plain `400` with no `code` and deliberately no mention of goals — reallocation talk is only relevant when reallocating is actually the fix, and it's actively misleading on an account with no goals at all.
2. **Soft ceiling — `freeBalance < amount <= currentBalance`:** the money exists but is earmarked to a goal. Reallocating goal money genuinely can close the gap, so this is the only case that gets `ApiErrorCodes.GOAL_ALLOCATION_SHORTFALL` with the `details` payload above.

An account with no active goals never reaches the soft ceiling: `freeBalance == currentBalance` when `Σ(goal progress) = 0`, so any shortfall there is a hard-ceiling shortfall by definition — no separate "no goals" branch needed. Both messages fold the concrete `shortfall` and `freeBalance`/`currentBalance` figures plus an explicit next step ("add `goalAllocations` totalling at least ₹X") directly into the text, so the client renders the fix without re-deriving it from `details`.

**Error codes — introduced selectively, not per-message:** every `ApiException` carries the same code as its HTTP status (`"BAD_REQUEST"`, `"NOT_FOUND"`, etc.) unless the frontend's *behavior* genuinely needs to diverge from "display this message and stop." Two codes exist in `ApiErrorCodes` (`shared.exception`, alongside `ApiException`), one per distinct required frontend action — never reused across two different ones, even when the underlying check is the same shared guard:
- `GOAL_ALLOCATION_SHORTFALL` — across `POST /transactions` create, edit tier 4, and `PUT /accounts/{id}` balance correction — tells the client to open a goal-allocation picker and retry with a `goalAllocations` payload.
- `DELETE_REQUIRES_CONFIRMATION` (see BR-19) — on `DELETE /transactions/{id}` only — tells the client to show a confirm dialog (not a picker; delete has nothing to pick, the affected goal is already fixed by the transaction's own allocations) and retry the identical request with `confirm=true` on confirmation. A plain, code-less `400` (the hard-ceiling case, either endpoint) means neither — just an alert, nothing to confirm or pick, since no choice the client could offer would change the outcome.

**`PUT /accounts/{id}` balance correction (BR-20) — a different shape:** here `newBalance` *is* the proposed balance itself, not a withdrawal amount layered on top of one, so there's no separate "hard ceiling" comparison to make. Instead: if the account has no active goals at all, `earmarked` is `0`, and any shortfall is by definition a plain negative-balance request — goal-free message, no code. Otherwise the coded shortfall applies as above, and — since the client can retry within the same request — a supplied `goalAllocations` payload is validated to sum to exactly the shortfall before being applied; only then does the correction proceed.

**Per-goal bounds, both directions:** decreasing a goal's earmarked amount (withdrawal) can't exceed its `currentProgress`; increasing it can't push `currentProgress` past `targetAmount`. The increase-direction cap has no live call path yet (every current caller passes `DECREASE` only) — it exists ahead of a future feature (e.g. crediting a goal from `INCOME`) that will need it.

**Allocation-item validation (hardened post-ship, same v1.5.0):** two gaps surfaced testing BR-20 that applied equally to BR-19, since both call the same shared method. First, `GoalAllocationItem.amount` had no positivity constraint at the application layer — nothing stopped a negative amount from reaching `applyAllocations`, where a `DECREASE` call would compute `currentProgress.subtract(negative)`, i.e. an *increase*. In practice this never silently corrupted a goal: `transaction_goal_allocations` has carried `CHECK (amount > 0)` and `UNIQUE (transaction_id, goal_id)` since its very first migration (V7), and because `applyAllocations` runs inside `@Transactional`, hitting either constraint at flush/commit rolled back the *whole* transaction atomically — including the goal's `currentProgress` mutation from earlier in the same loop. The real symptom was an unhandled `DataIntegrityViolationException` surfacing as a generic 500 "An unexpected error occurred," not a corrupted goal. Second, none of the three request DTOs (`CreateTransactionRequest`, `UpdateTransactionRequest`, `UpdateAccountRequest`) cascaded validation into the `goalAllocations` list at all — Bean Validation needs `@Valid` on the container field to walk into list elements, the same way a NestJS DTO needs `@ValidateNested()` + `@Type()` on an array field before `class-validator` will look inside it. Fixed by adding a `@DecimalMin(inclusive = false)` constraint to `GoalAllocationItem.amount` and `@Valid` to all three DTOs together — neither half does anything without the other — plus the same duplicate-`goalId` check restated at the application layer in `GoalAllocationService.applyAllocations`, ahead of the DB constraint. The value of both fixes is failing at the API boundary with a clean `400` and a specific message, instead of leaking an internal database exception as an opaque `500` — not preventing data corruption, which the schema's own constraints already guaranteed.

**`TransactionResponse`** gained a `goalAllocations: [{ goalId, goalName, amount }]` breakdown, present (possibly empty) on every transaction, list and detail alike — surfacing what previously required a failed edit attempt to discover.

**Delete and update** both fully reverse a transaction's allocation rows (and the corresponding goal progress) before any new state is applied — verified end-to-end, not just by reading the `@Transactional` annotation.

**`PUT /accounts/{id}` (balance correction, BR-20):** the second trigger point the original regression came from — editing an account's balance directly, which previously never touched a linked goal's progress at all. Reuses the same structured payload and per-goal guard as above, but needs no tiered reconciliation: unlike a transaction edit, a balance correction is always a brand-new `SETTLEMENT/Adjustment` event (BR-02), never an edit to a prior one, so there's nothing to reconcile against — only a single validate-or-commit check.

- Trigger: `earmarked = Σ(currentProgress of the account's active goals)`. If the corrected `currentBalance` is still `≥ earmarked`, nothing goal-related happens — the correction only reduces free balance, same as before this feature existed.
- If the new balance drops below `earmarked`, `shortfall = earmarked − newBalance`. No `goalAllocations` supplied → `400` with the same `InsufficientFreeBalanceDetails` shape as the transaction case (`freeBalance` here computed against the *pre-edit* balance, for context).
- `goalAllocations` supplied → guard is `sum(allocations) == shortfall`, exactly. **Corrected post-ship** (same v1.5.0): the guard originally allowed `sum(allocations) ≥ shortfall`, on the reasoning that covering more than strictly required should be fine. Testing showed this let a client silently deflate goal progress well beyond what the balance change actually required — e.g. a ₹1,000 shortfall "covered" by ₹1,000 from *each* of two goals, quietly turning a ₹1,000 correction into a ₹2,000 loss of earmarked money with no transaction explaining the extra ₹1,000. The guard now rejects both under- and over-allocation. Each individual amount is still bounded by that goal's own `currentProgress` via the same per-goal DECREASE guard `applyAllocations` already enforces — this fires independently of the aggregate check, e.g. a goal with only ₹5,000 earmarked can't supply ₹8,000 toward the shortfall even if the total across goals would otherwise cover it.
- If `goalAllocations` is supplied but turns out not to be needed — the corrected balance still covers `earmarked` after all, or the balance didn't change at all — the correction still succeeds, now returning an `info` message (not `warning` — see §6) instead of silently discarding the unused selection.
- The allocation rows attach to the `SETTLEMENT/Adjustment` transaction this correction creates, exactly like a withdrawal TRANSFER's rows attach to itself — visible the same way in that transaction's `goalAllocations` breakdown.

This closes the second half of the originally reported regression — a manual balance correction on a goal-linked account no longer leaves its goals' progress silently stale.

**Query model simplified: `mode`/`anchor` dropped, plain `from`/`to` only (same day, v1.5.0):** `GET /transactions` and `GET /analytics/cashflow-summary` both ended up on a single, explicit `from`/`to` query contract, replacing a more complex `mode`/`anchor` design that never reached the frontend. See "Period filtering — `GET /transactions` and `GET /analytics/cashflow-summary`" under §6 Transactions for the full rationale and the resulting contract.

**Generalized beyond TRANSFER, and SETTLEMENT fully locked (same v1.5.0):** the guard and tiers above protect one invariant — `account.currentBalance ≥ Σ(currentProgress of active goals on it)` — not a TRANSFER-specific rule. It applies equally to an `INCOME` being reduced or an expense-type amount being increased on edit, and to a TRANSFER crediting a goal via `toGoalId` (previously exempted from checking its own source account at all, since the destination side is a deposit and was assumed not to need one — but the *source* account loses money regardless of where it's going). Deletion enforces the same invariant with no ask tier, simulating both the balance and goal-allocation reversal in memory before checking, so the result always reflects the account's true post-delete state. `SETTLEMENT` is excluded entirely — BR-11 is now a full edit-and-delete lock, not a notes-only restriction. The envelope also gained a dedicated `info` field, separate from `warning` — every "goal money released, nothing to act on" message above now uses it; see §6. Full current behavior lives in BR-11, BR-13, BR-19, and BR-20 — this box records what changed, those sections describe what the system does today.

</details>

---

## Table of Contents
1. [Application Overview](#1-application-overview)
2. [User Flows & App Modes](#2-user-flows--app-modes)
3. [Complete Entity Catalogue](#3-complete-entity-catalogue)
4. [Database Schema (SQLite)](#4-database-schema-sqlite)
5. [Java Module Structure](#5-java-module-structure)
6. [Complete API Contract](#6-complete-api-contract)
7. [Computed Metrics Reference](#7-computed-metrics-reference)
8. [Seed Data](#8-seed-data)
9. [Key Business Rules](#9-key-business-rules)
10. [Screens-to-API Mapping](#10-screens-to-api-mapping)
11. [Deferred to Post-MVP](#11-deferred-to-post-mvp)

---

## 1. Application Overview

**MnyAce** is an offline-first personal cashflow management app for Indian users.  
Currency: INR (₹). Financial year: April 1 → March 31.  
Data is stored locally on-device in SQLite. No cloud database.  
LLM integration provides analytics and insights on demand.

**Core proposition:**
- Track cashflows in a simple manner — log what comes in and what goes out
- Add planned amounts — known future recurring payments or income
- Define realistic savings goals with timelines

**Design principle on income:** Income source diversity is not a setup question. A user with salary, freelance, and rental income simply logs three Income transactions. The data emerges from usage. The LLM analyses the pattern. No wizard required.

**Bottom navigation tabs:** Home · Cash Flow · Goals · More

---

## 2. User Flows & App Modes

### Mode 1 — First Launch (Setup)
Sequential 3-step wizard shown on dashboard after Sign Up, until all steps are complete:

1. **Setup Accounts** → Add bank/savings accounts with opening balance
2. **Add Planned Amounts** → Known recurring income/expenses (**Phase 2 — `onboardingChecklist.plannedAmountsAdded` is hardcoded `false` in MVP**)
3. **Define Savings Goals** → Named goals with target, account, timeline

The dashboard tracks completion and updates its message after each step is done.

### Mode 2 — Ongoing Daily Use
- Add Cash Flow entries (Expense / Income / Transfer)
- Review Dashboard (balance, targets, last entries)
- Monitor Goals progress
- Review and manage Planned Amounts

---

## 3. Complete Entity Catalogue

### 3.1 User
Derived from: Sign Up screen (page 4)

| Field | Type | Notes |
|---|---|---|
| `id` | UUID | Primary key |
| `firstName` | String | Required |
| `lastName` | String | Required |
| `email` | String | Unique, used for login |
| `passwordHash` | String | BCrypt hashed, never stored plain |
| `onboardingStep` | Integer | 0=not started, 1=accounts done, 2=planned done, 3=complete |
| `consentVersion` | String | Version of the Privacy Policy and Terms accepted at sign-up (for example `2026-12-11`); `null` when the client did not send one — see BR-31 |
| `consentAcceptedAt` | LocalDateTime | Server time the consent was submitted; `null` when none was recorded |
| `adultConfirmed` | Boolean | The person confirmed they are 18 or over; `null` when not sent |
| `createdAt` | LocalDateTime | |
| `updatedAt` | LocalDateTime | |

---

### 3.2 UserProfile
Preferences only. No income profiling. 1:1 with User.

| Field | Type | Notes |
|---|---|---|
| `id` | UUID | Primary key |
| `userId` | UUID | FK to User, unique |
| `defaultCurrency` | String | Default `INR` |
| `financialYearStartMonth` | Integer | Default 4 (April) |
| `motivationalQuotesEnabled` | Boolean | Subheader quote on dashboard |
| `createdAt` | LocalDateTime | |

---

### 3.3 Account
Derived from: Add Account screen (page 38), Accounts list (page 39), Excel Accounts sheet

| Field | Type | Notes |
|---|---|---|
| `id` | UUID | Primary key |
| `userId` | UUID | FK to User |
| `name` | String | e.g. "MAXIS Bank", "India Bank". For a listed bank the server sets it from the catalog (BR-35) |
| `type` | Enum | `CASH`, `BANK`, `WALLET`. Users create only `BANK` and `WALLET` accounts; the one `CASH` account is seeded (BR-32) |
| `currentBalance` | BigDecimal | Source of truth — updated with every transaction |
| `currency` | String | Default `INR` |
| `colorKey` | String, nullable | One of the app's ten colour names (BR-36), for any account that is not at a listed bank: `WALLET`, `BANK` with `customBank`, and `CASH` (fixed to `green`). Null for an account at a listed bank. Never free text |
| `colorLight`, `colorDark` | String, nullable | Response-only: a listed bank's colour as `#RRGGBB`, for text on a white page and on a `#121212` page, read from the catalog so a change reaches existing accounts. Null for every other account (BR-36) |
| `bankCode` | String, nullable | The account's bank: a code from the bank catalog, or the user's own code when `customBank` is set. `BANK` only; null on `CASH` and `WALLET`, and on any account created before the catalog existed (BR-35) |
| `customBank` | Boolean | `true` when the user entered the bank themselves instead of picking it from the catalog. Stored so a code added to the catalog later is never mistaken for a listed bank. `false` unless `bankCode` is set (BR-35) |
| `accountSuffix` | String, nullable | Last 3 or 4 digits of the bank account, digits only. Required for a new `BANK` account; `BANK` only (BR-33) |
| `cardSuffixes` | List of String | Last 4 digits of each debit card, up to 5, no repeats. Empty by default. `BANK` only (BR-33) |
| `displayOrder` | Integer | For UI ordering |
| `isActive` | Boolean | Soft delete flag |
| `createdAt` | LocalDateTime | The setup date BR-13 compares against. Returned on every account response as an ISO-8601 instant (e.g. `2026-11-22T10:15:00.123Z`); never client-set and never changed by an edit. The app uses it as the earliest date a bank message may be imported for the account, since `currentBalance` is a snapshot taken at setup |
| `goalLinked` | Boolean | Response-only, not a stored column — `true` when the account backs at least one active, non-completed goal (same rule as BR-12's protected-account check). Drives the piggy-bank icon on the Accounts screen. |
| `hasTransactions` | Boolean | Response-only, not a stored column. `true` when the user has entered a transaction on the account, as source or transfer destination; the system's own `SETTLEMENT` rows do not count. While `true` the account's bank cannot be changed (BR-35), so the app can disable the bank picker. |

**Key design decision:** `currentBalance` is kept in sync in real-time as transactions are posted. It is never recomputed from history. This makes balance reads instant regardless of how many transactions exist.

**Type revision (post v1.1.0):** Original draft listed `CASH, SAVINGS, CURRENT, WALLET` — four values mixing two unrelated classification axes (where money sits, vs. bank account sub-type). Revised to three values, each answering a question a user actually recognises:
- `CASH` — physical cash, no bank involved. Not user-created: every user gets exactly one account of this type, named `Cash`, opening at ₹0 (BR-32)
- `BANK` — any bank account, savings or current. The Savings/Current distinction is informational only (the app's logic never behaves differently between them — both just hold a balance), so it lives in the account `name` (e.g. "MAXIS Bank Savings") rather than as a separate enforced type.
- `WALLET` — digital prepaid wallet balance (Paytm, PhonePe, Amazon Pay). Distinct from UPI, which is a payment rail moving money between bank accounts, not a balance-holding account type — a UPI payment still debits a `BANK` account.

`CREDIT` was considered and deliberately excluded from this enum — credit cards are structurally different (billing cycle, credit limit, carry-forward balance) and belong to their own entity. See Deferred to Post-MVP below.

---

### 3.4 TransactionType (Enum)
Derived from: Excel Types sheet, narrowed to 8 active values for MVP — see §11 for deferred `CC_CREDIT`

```
FIXED_EXPENSE      → Regular, predictable (rent, EMI, insurance)
VARIABLE_EXPENSE   → Day-to-day spending (groceries, fuel, food)
INCOME             → Any money received — salary, freelance, rental, gifts
LENDING            → Money lent to someone else
BORROWING          → Money borrowed from someone
REPAYMENT          → Paying back a debt or credit card bill
SETTLEMENT         → System-generated balance correction (see below)
TRANSFER           → Moving money between own accounts or to a goal
```

**Note on INCOME:** This single type covers all income sources. Whether salary, freelance, business, or rental — it is all `INCOME`. The `notes` field and `category` provide context. No classification wizard needed.

**Note on SETTLEMENT — design rationale:** `SETTLEMENT` is never created directly by a user filling out the Add Entry form. It is always system-generated, in exactly two scenarios, both covered in §9 (BR-01, BR-02). This mirrors the **Adjustment Method** used by real banks for correcting reconciliation errors: the original record is never edited; a new entry is appended that bridges the gap to the correct balance, with the discrepancy and resolution captured in that new entry's description — never silently merged into prior history. This is why `Transaction.notes` is immutable once created for `SETTLEMENT` rows specifically (see §9, BR-11): system-generated financial records are append-only, not mutated, matching standard banking reconciliation practice.

---

### 3.5 Category
Derived from: Excel Categories sheet (34 items)

| Field | Type | Notes |
|---|---|---|
| `id` | UUID | Primary key |
| `name` | String | e.g. "Groceries", "Rent", "Food & Beverages" |
| `icon` | String | Emoji for UI display |
| `isSystem` | Boolean | True = seeded, cannot be deleted by user |
| `isActive` | Boolean | User can hide categories |
| `isInternal` | Boolean | True = reserved for system-generated transactions only, never returned by `GET /categories`, never accepted by `POST`/`PUT /transactions` — see BR-17. Currently one row: `Opening Balance` (`cat-35`, used by BR-01). Distinct from `isSystem`/`isActive`: those describe a category a user can see and pick, just not delete or hide-toggle; `isInternal` means the user never sees or picks it at all. |
| `displayOrder` | Integer | |

---

### 3.6 Transaction
Derived from: Cash Flow screens (pages 30–36), Excel monthly sheets

**The central entity. Every money movement is a transaction.**

| Field | Type | Notes |
|---|---|---|
| `id` | UUID | Primary key |
| `userId` | UUID | FK to User |
| `date` | LocalDate | The effective/transaction date — when the money actually moved. User-selected, defaults to today, editable to any past date at entry time. |
| `type` | TransactionType | Enum |
| `categoryId` | UUID | FK to Category |
| `accountId` | UUID | FK to Account — the source account |
| `toAccountId` | UUID | FK to Account — nullable, used for TRANSFER between accounts |
| `toGoalId` | UUID | FK to Goal — nullable, used for TRANSFER *arriving* at a goal. Never set alongside a `transaction_goal_allocations` row — see §3.8a. |
| `amount` | BigDecimal | Always stored as positive. Sign derived from type at read time. |
| `goalCreditApplied` | BigDecimal | *(added v1.5.0)* Nullable — only set for a TRANSFER with `toGoalId`. How much of `amount` actually landed on the goal's `currentProgress`, after BR-23's headroom clamp. Serialized on `TransactionResponse` — see BR-23. |
| `notes` | String | Description, set at creation. Editable via `PUT` for all types except `SETTLEMENT` — see BR-11. |
| `source` | Enum | `MANUAL` (default) or `SMS`: how the transaction was created. Set at creation, never edited. Returned on every transaction (BR-34). |
| `merchant` | String, nullable | The counterparty an imported SMS named (max 100, trimmed, blank is null). Set by the app for SMS imports only; write-once and write-only, not returned and not editable (BR-34). |
| `importRef` | String, nullable | Client-generated key (max 64) for an imported transaction. Unique per user; a repeat is refused (BR-34). Write-only: set at creation, not returned. |
| `financialYear` | String | e.g. `FY24-25` — derived server-side from `date`, not user input. See "Two calendars" below. |
| `month` | Integer | 1–12, where 1=April, 12=March — derived server-side. See "Two calendars" below. |
| `calendarMonth` | Integer | Standard calendar month 1–12, derived server-side from `date` |
| `calendarYear` | Integer | Standard calendar year, derived server-side from `date` |
| `isPlanned` | Boolean | True if spawned from a PlannedAmount |
| `plannedAmountId` | UUID | FK to PlannedAmount — nullable |
| `createdAt` | LocalDateTime | System-stamped the instant the row is saved. See "Transaction date vs. entry date" below. |
| `updatedAt` | LocalDateTime | |

**Amount sign convention:** Store absolute positive value. The display sign (+/-) is derived from `type` at query time by the service layer, never stored.

**Transfer rules:** Exactly one of `toAccountId` or `toGoalId` must be set when `type = TRANSFER`. Both null = validation error. Both set = validation error.

**Immutability:** `notes` is fixed at creation for `SETTLEMENT` transactions — system-generated notes must never be altered, matching real bank reconciliation practice. For every other type, `PUT /transactions/{id}` may also correct `notes`, alongside `amount`, `category`, and `date`. `type`, `accountId`, `toAccountId`, and `toGoalId` are never editable via `PUT` regardless of transaction type — changing what a transaction fundamentally is or where it moves money means deleting it and creating a new one, not rewriting it in place. See BR-11.

**Two calendars — why `financialYear`/`month` AND `calendarMonth`/`calendarYear` both exist:**

Every transaction date can be read through two different lenses, both valid, answering different questions:

- *Regular calendar lens* (`calendarMonth`, `calendarYear`) — January is month 1, December is month 12. This is what the Cash Flow screen's "This Month" / back-forward navigation uses (Figma p30) — a user expects it to behave like every calendar app they've ever used.
- *Financial year lens* (`financialYear`, `month`) — April is month 1, March is month 12, matching how Indian household/government/corporate budgeting actually works, and how the original Excel sheet (one sheet per FY month) was structured.

Example — **14 January 2026**: regular calendar says `calendarYear=2026, calendarMonth=1`. Financial year says this date falls in FY25-26 (April 2025 → March 2026), and counting April as month 1 means January is the 10th month of that year → `financialYear="FY25-26", month=10`.

Example — **14 June 2025**: regular calendar says `calendarMonth=6`. Financial year says `financialYear="FY25-26", month=3` (April=1, May=2, June=3). Same actual month, two different numbers — this disagreement is exactly why both must be stored, not just one.

**Why stored, not computed on demand:** Both lenses are used in frequent, indexed `WHERE`-clause queries (`idx_transactions_user_fy_month` — §4) — the Cash Flow screen filters by regular month constantly, `MonthSummary` filters by financial year constantly. A database can only build a fast index over a value that physically exists on the row; it cannot index a calculation that would otherwise need to be redone per-row, per-query. Storing both once at creation, server-side only (never client-supplied — see BR-04), trades a small amount of redundant data for indexed, instant filtering on both calendars. This is the same category of deliberate denormalization as `account.currentBalance` (BR-05) — safe specifically because there is exactly one code path that ever writes these fields.

**Transaction date vs. entry date — handling late-logged transactions:**

A real, common scenario: a transaction happens Wednesday, the user forgets, and logs it Thursday evening, correctly backdating `date` to Wednesday in the Add Entry form. This is normal, expected use of the existing `date` field — no special handling needed at entry time.

`date` captures *when the money moved* (user-selected, user-owned). `createdAt` captures *when the row was physically saved* (system-stamped, immutable). These two fields together fully represent the distinction — no additional stored or computed field is needed for the MVP. A late-logged entry is simply one where `date` and `createdAt`'s calendar day differ; this is observable from the data already present on the row, and can be surfaced in a future UI feature if a genuine screen requirement for it emerges. Not built speculatively now.

---

### 3.6a TransactionGoalAllocation *(added v1.5.0)*
Derived from: the multi-goal-per-account gap discovered testing BR-07's withdrawal path.

A one-to-many child ledger recording exactly which goal(s) a withdrawal `TRANSFER` drew from, and how much from each. Exists so an account can back more than one active goal without ambiguity about which goal a given withdrawal affects — the previous approach (implicit, via a singular goal-per-account lookup) could not represent this at all.

| Field | Type | Notes |
|---|---|---|
| `id` | UUID | Primary key |
| `transactionId` | UUID | FK to Transaction, `ON DELETE CASCADE`, not updatable |
| `goalId` | UUID | FK to Goal, not updatable |
| `amount` | BigDecimal | The portion of the transaction drawn from this goal. Not updatable — a change in allocation deletes and recreates the row, never edits it in place, mirroring `SETTLEMENT`'s append-only philosophy (§3.4). |
| `createdAt` | LocalDateTime | No `updatedAt` — rows are never edited, only deleted and recreated. |

**Unique constraint:** `(transactionId, goalId)` — a transaction can allocate to a given goal at most once.

**Relationship to `to_goal_id`:** mutually exclusive on the same transaction. `to_goal_id` (§3.6) is the *arrival* tag — a TRANSFER crediting one goal directly. This table is the *withdrawal* ledger — a TRANSFER debiting one or more goals. A transaction is either arriving at a goal or withdrawing from one or more goals, never both (enforced by BR-15's "destination ≠ source" rule making the two paths structurally disjoint).

**Free balance (computed, not stored):** `account.currentBalance − Σ(currentProgress of that account's active, non-completed goals)`. See BR-19.

**Repository sums for net-savings reporting (added v1.5.0):** `TransactionGoalAllocationRepository.sumByUserIdAndDateRange`/`sumByUserIdAndCalendarMonth` total this table's `amount` column, joined back to `Transaction` for the user/period filter (the allocation row itself has no date or user column). Wrapped by `GoalAllocationService.sumWithdrawalsByDateRange`/`sumWithdrawalsByCalendarMonth`, which both Dashboard and Analytics now subtract from their gross TRANSFER-to-goal figures — see the Dashboard and Analytics sections below.

---

### 3.7 PlannedAmount
Derived from: Planned Amounts screens (pages 21–25)

Known future recurring payments or income. Examples: House Rent (monthly), Netflix, Bike Insurance, Salary.

| Field | Type | Notes |
|---|---|---|
| `id` | UUID | Primary key |
| `userId` | UUID | FK to User |
| `name` | String | e.g. "House Rent", "Netflix", "Salary" |
| `direction` | Enum | `EXPENSE` or `INCOME` |
| `amount` | BigDecimal | |
| `categoryId` | UUID | FK to Category |
| `frequency` | Enum | `DAILY`, `WEEKLY`, `FORTNIGHTLY`, `MONTHLY`, `QUARTERLY`, `YEARLY`, `ONE_TIME` |
| `startDate` | LocalDate | |
| `endDate` | LocalDate | Nullable — null means "Never" |
| `nextDueDate` | LocalDate | Computed and stored — drives "in X days" display |
| `isActive` | Boolean | |
| `icon` | String | Emoji for display |
| `createdAt` | LocalDateTime | |

**Key insight:** The "in X days" countdown in the list is `nextDueDate - today`. When > 30 days away, show the actual date (e.g. "5 August"). After each occurrence passes, `nextDueDate` advances by the `frequency` interval.

---

### 3.8 Goal
Derived from: Goals screens (pages 26–29), Excel Goals sheet

| Field | Type | Notes |
|---|---|---|
| `id` | UUID | Primary key |
| `userId` | UUID | FK to User |
| `name` | String | e.g. "Vacation Fund", "Emergency Fund", "Downpayment" |
| `targetAmount` | BigDecimal | Total amount to reach. Caps how far `currentProgress` may rise — see BR-19. Editable via PUT, but cannot drop below `currentProgress` — see BR-21. |
| `accountId` | UUID | FK to Account where goal savings are held. Any account type allowed — see BR-12 for protection behaviour. Editable via PUT only while `currentProgress` is 0 — see BR-21. |
| `startDate` | LocalDate | Immutable once the goal is created — anchors the frozen `plannedMonthlySavings` pace. Not accepted on `UpdateGoalRequest` at all. |
| `endDate` | LocalDate | Drives monthly savings calculation. Editable via PUT in either direction (extend or shorten) — see BR-21. |
| `currentProgress` | BigDecimal | Moves in both directions — increases on arrival (BR-07) or an explicit allocation increase, decreases on withdrawal (BR-07/BR-19). Bounded between 0 and `targetAmount`. |
| `monthlySavingsRequired` | BigDecimal | Serialized as `plannedMonthlySavings` in API responses. Computed: `targetAmount / totalMonths` (startDate to endDate), ignoring `currentProgress` entirely — a frozen plan, re-baselined only when `targetAmount` or `endDate` change via PUT. See BR-21. |
| `displayOrder` | Integer | User can drag to reorder |
| `status` | String | `IN_PROGRESS` or `COMPLETED` in practice — see BR-22. `UPCOMING`/`PAUSED` remain in the DB `CHECK` constraint (baseline migration) but the application never sets either; no automatic transitions — see §11. A goal not yet started is still `IN_PROGRESS` — see the computed `isUpcoming` flag below and BR-24. |
| `isActive` | Boolean | Soft delete |
| `createdAt` | LocalDateTime | |
| `updatedAt` | LocalDateTime | Added: goal fields (targetAmount, endDate, status) are editable — audit timestamp warranted. |

**Computed at read time (not stored):**
- `progressPercentage` = (currentProgress / targetAmount) × 100
- `currentMonthlySavingsRequired` = `max(0, averagePaceNeeded - creditedThisMonth)`, where `averagePaceNeeded = (targetAmount - currentProgress + creditedThisMonth) / monthsRemaining` — pace as of the *start* of this calendar month (progress excluding this month's own credit), with this month's credit then subtracted once. The live "what do I need to do from here" figure, distinct from the frozen `plannedMonthlySavings` above — an already-met pace reads `0`, not a stale leftover figure. See BR-21 and BR-25.
- `monthsRemaining` = calendar months between today and `endDate`, ignoring day-of-month — see BR-21.
- `isUpcoming` = `startDate.isAfter(today)` — a goal whose start date hasn't arrived yet. Recomputed on every read, not stored or transitioned by any background process — see BR-24.
- `isBehindSchedule` = `!isUpcoming && plannedMonthlySavings > 0 && currentMonthlySavingsRequired > plannedMonthlySavings` — true once the live pace needed has risen past the original frozen plan. See BR-25.
- `creditedThisMonth` (internal, not serialized) = net amount credited to *this* goal in the current calendar month — deposits (`transaction.goalCreditApplied` for TRANSFERs crediting this goal) minus withdrawals (`TransactionGoalAllocation.amount` for allocation rows against this goal). See BR-25.
- `savedThisMonth` = sum of TRANSFER transactions to this goal in current calendar month

Every `today` above resolves via `AppClock` (pinned to `Asia/Kolkata`), not the server JVM's own default timezone — see BR-25.

**An account may back more than one active goal (v1.5.0):** the original singular per-account goal lookup used for withdrawal crediting has been replaced by the allocation ledger (§3.6a) precisely to support this — an account like "Axis Bank" can simultaneously back an Emergency Fund and a Vacation goal, each tracked independently.

---

### 3.9 FinancialYear
Derived from: Excel FY structure (April–March)

| Field | Type | Notes |
|---|---|---|
| `id` | UUID | Primary key |
| `userId` | UUID | FK to User |
| `label` | String | e.g. `FY24-25` |
| `startDate` | LocalDate | Always April 1 |
| `endDate` | LocalDate | Always March 31 of next year |
| `isActive` | Boolean | Current FY flag |

Created automatically when user's first transaction falls into a new financial year.

---

### 3.10 MonthSummary
Derived from: Excel monthly sheet headers, Cash Flow summary cards

The 10 key metrics per month, computed from transactions and cached for performance.

| Field | Type | Notes |
|---|---|---|
| `id` | UUID | Primary key |
| `userId` | UUID | FK to User |
| `financialYear` | String | e.g. `FY24-25` |
| `month` | Integer | 1–12, April-based |
| `calendarMonth` | Integer | |
| `calendarYear` | Integer | |
| `totalIncome` | BigDecimal | Sum of INCOME transactions |
| `totalExpense` | BigDecimal | Sum of expense-type transactions (absolute) |
| `balance` | BigDecimal | totalIncome − totalExpense |
| `balancePercentage` | BigDecimal | balance / totalIncome × 100 — drives the ring on dashboard |
| `totalDebt` | BigDecimal | Outstanding borrowings + CC balances |
| `totalSavings` | BigDecimal | Sum of TRANSFER transactions to savings/goals |
| `savingsRate` | BigDecimal | totalSavings / totalIncome × 100 |
| `debtIncomeRatio` | BigDecimal | totalDebt / totalIncome × 100 |
| `dailyExpenseLimit` | BigDecimal | balance / remaining days in month |
| `totalCreditBill` | BigDecimal | **Deferred** — depends on `CC_CREDIT` type, see §11. Field reserved, value stays 0 in MVP. |
| `totalOutstanding` | BigDecimal | Carried forward from previous month |
| `isDirty` | Boolean | True = needs recomputation after a transaction change |
| `lastComputedAt` | LocalDateTime | |

**Unique constraint:** (userId, financialYear, month)

---

### 3.11 Invite

Derived from: invite-only onboarding decision (v1.4.0) — replaces open self-registration.

An `Invite` is a short-lived state machine, not a permanent record like the entities above: it exists only to carry a new person from "an admin typed their email" to "a verified `User` row exists," then keeps its shell around (with secrets cleared) as a completed audit trail.

| Field | Type | Notes |
|---|---|---|
| `id` | UUID | Primary key |
| `email` | String | The address the admin invited |
| `token` | String | Unique, unguessable (32 random bytes, URL-safe base64) — the invite link's identity, not a JWT |
| `status` | Enum | `PENDING` → `AWAITING_OTP` → `COMPLETED`, see below |
| `invitedBy` | UUID | FK to User (the admin) |
| `expiresAt` | LocalDateTime | 7 days from creation |
| `pendingFirstName` | String | Staged, not on a real `User` until OTP verifies |
| `pendingLastName` | String | Staged, not on a real `User` until OTP verifies |
| `pendingPasswordHash` | String | Staged, BCrypt hashed; cleared once the `User` is created |
| `pendingConsentVersion`, `pendingConsentAt`, `pendingAdultConfirmed` | String, LocalDateTime, Boolean | The consent staged at sign-up, copied onto the `User` when it is created and then cleared — see BR-31 |
| `otpCodeHash` | String | BCrypt hashed 6-digit code; cleared once the `User` is created |
| `otpExpiresAt` | LocalDateTime | 10 minutes from issue |
| `otpAttempts` | Integer | Guesses spent over the invite's whole lifetime — not reset by a resend; capped at 10, after which a new invite is required |
| `createdAt` | LocalDateTime | |
| `updatedAt` | LocalDateTime | Doubles as the resend-cooldown anchor — see BR-18 |

**Status transitions:**
- `PENDING` — invite created and emailed, nobody has clicked through yet.
- `AWAITING_OTP` — the invited person submitted their name/password; a code has been emailed and is awaiting verification.
- `COMPLETED` — OTP verified, `User` created, staged secrets cleared. Terminal.

See BR-18 for the full onboarding/OTP business rules.

---

### 3.12 RefreshToken

One row per login/device, not per user — a `User` can hold several active `RefreshToken`s at once, one per signed-in device. Never the raw opaque token itself, only its SHA-256 hash: rotation and reuse-detection only ever need an exact-match lookup, and a 256-bit random token's entropy already makes brute-forcing infeasible regardless of hash speed, so there's no case for BCrypt's deliberate slowness here the way there is for `User.passwordHash`.

| Field | Type | Notes |
|---|---|---|
| `id` | UUID | Primary key |
| `userId` | UUID | FK to User |
| `tokenHash` | String | SHA-256 hex of the raw opaque token, unique, immutable |
| `familyId` | String | Shared across one rotation chain (one login/device) — see BR-26 |
| `deviceLabel` | String | Optional, client-supplied at sign-in, at most 100 characters; `null` if omitted |
| `ipAddress` | String | Network of the caller at sign-in, not the exact address: the first three bytes of an IPv4 address (`203.0.113.0`) or the first six of an IPv6 one, from the first `X-Forwarded-For` entry; copied across rotations; `null` if unknown. Display only, never checked — see BR-30 |
| `userAgent` | String | `User-Agent` at sign-in, capped at 255 characters, copied across rotations; display only |
| `expiresAt` | LocalDateTime | 30 days from issue, never later than the end of the session (`sessionStartedAt` + 90 days), immutable |
| `sessionStartedAt` | LocalDateTime | When the original sign-in happened; carried unchanged across every rotation, immutable — see BR-26 |
| `revokedAt` | LocalDateTime | `null` while active; set on rotation, logout, or reuse-detected cascade — deleted only after the token has long expired, see BR-26 |
| `lastActiveAt` | LocalDateTime | Last authenticated request made with this session, written at most once per `session.last-active-throttle-seconds` (60) — see BR-30. Set to the issue time on sign-in and on every rotation |
| `createdAt` | LocalDateTime | |

See BR-26 for the full rotation and reuse-detection rule set.

---

### 3.13 PasswordReset

One row per emailed password-reset code. Only an HMAC of the code is stored, never the code itself. Rows are also the daily count of reset emails sent, which is how BR-29 keeps within the mail quota, so they are kept for 2 days after creation before the cleanup job deletes them.

| Field | Type | Notes |
|---|---|---|
| `id` | UUID | Primary key |
| `userId` | UUID | FK to User |
| `codeHash` | String | HMAC-SHA256 (hex) of `userId:code`, keyed from the server secret — see BR-29 |
| `expiresAt` | LocalDateTime | 15 minutes after creation, immutable |
| `attempts` | int | Wrong or right guesses spent on this code; the code dies at 5 |
| `createdAt` | LocalDateTime | Also counts toward the daily email budget |
| `usedAt` | LocalDateTime | `null` while open; set on success, or when a newer request replaces the code |

See BR-29 for the full rule set.

---

## 4. Database Schema (SQLite)

### SQLite type notes:
- No native UUID → store as `TEXT`
- No native Boolean → store as `INTEGER` (0=false, 1=true)
- No native Enum → store as `TEXT` with `CHECK` constraints
- No native BigDecimal → store as `REAL` for amounts
- Dates → `TEXT` in `YYYY-MM-DD` format
- Timestamps → `TEXT` in `YYYY-MM-DDTHH:MM:SS` format

```sql
-- ============================================================
-- USERS
-- ============================================================
CREATE TABLE users (
    id TEXT PRIMARY KEY,
    first_name TEXT NOT NULL,
    last_name TEXT NOT NULL,
    email TEXT UNIQUE NOT NULL,
    password_hash TEXT NOT NULL,
    role TEXT NOT NULL DEFAULT 'MEMBER',
    onboarding_step INTEGER NOT NULL DEFAULT 0,
    consent_version TEXT,
    consent_accepted_at TIMESTAMP,
    adult_confirmed BOOLEAN,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);

-- ============================================================
-- INVITES (invite-only onboarding — see spec §3.11, BR-18)
-- ============================================================
CREATE TABLE invites (
    id                     TEXT      NOT NULL PRIMARY KEY,
    email                  TEXT      NOT NULL,
    token                  TEXT      NOT NULL UNIQUE,
    status                 TEXT      NOT NULL DEFAULT 'PENDING'
                               CHECK(status IN ('PENDING','AWAITING_OTP','COMPLETED')),
    invited_by             TEXT      NOT NULL REFERENCES users(id),
    expires_at             TIMESTAMP NOT NULL,
    pending_first_name     TEXT,
    pending_last_name      TEXT,
    pending_password_hash  TEXT,
    pending_consent_version TEXT,
    pending_consent_at     TIMESTAMP,
    pending_adult_confirmed BOOLEAN,
    otp_code_hash          TEXT,
    otp_expires_at         TIMESTAMP,
    otp_attempts           INTEGER   NOT NULL DEFAULT 0,
    created_at             TIMESTAMP NOT NULL,
    updated_at             TIMESTAMP NOT NULL
);

-- ============================================================
-- REFRESH TOKENS (rotation + reuse detection — see spec §3.12, BR-26)
-- ============================================================
CREATE TABLE refresh_tokens (
    id            TEXT      NOT NULL PRIMARY KEY,
    user_id       TEXT      NOT NULL REFERENCES users(id),
    token_hash    TEXT      NOT NULL UNIQUE,
    family_id     TEXT      NOT NULL,
    device_label  TEXT,
    ip_address    TEXT,
    user_agent    TEXT,
    expires_at    TIMESTAMP NOT NULL,
    session_started_at TIMESTAMP NOT NULL,
    revoked_at    TIMESTAMP,
    last_active_at TIMESTAMP NOT NULL,
    created_at    TIMESTAMP NOT NULL
);

CREATE INDEX idx_refresh_tokens_user ON refresh_tokens(user_id);
CREATE INDEX idx_refresh_tokens_family ON refresh_tokens(family_id);

-- ============================================================
-- PASSWORD RESETS (emailed one-time codes — see spec §3.13, BR-29)
-- ============================================================
CREATE TABLE password_resets (
    id         TEXT      NOT NULL PRIMARY KEY,
    user_id    TEXT      NOT NULL REFERENCES users(id),
    code_hash  TEXT      NOT NULL,
    expires_at TIMESTAMP NOT NULL,
    attempts   INTEGER   NOT NULL DEFAULT 0,
    created_at TIMESTAMP NOT NULL,
    used_at    TIMESTAMP
);

CREATE INDEX idx_password_resets_user ON password_resets(user_id);
CREATE INDEX idx_password_resets_created ON password_resets(created_at);

-- ============================================================
-- USER PROFILES (preferences only)
-- ============================================================
CREATE TABLE user_profiles (
    id TEXT PRIMARY KEY,
    user_id TEXT UNIQUE NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    default_currency TEXT NOT NULL DEFAULT 'INR',
    financial_year_start_month INTEGER NOT NULL DEFAULT 4,
    motivational_quotes_enabled INTEGER NOT NULL DEFAULT 1,
    created_at TEXT NOT NULL
);

-- ============================================================
-- ACCOUNTS
-- ============================================================
CREATE TABLE accounts (
    id TEXT PRIMARY KEY,
    user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    name TEXT NOT NULL,
    type TEXT NOT NULL CHECK(type IN ('CASH','BANK','WALLET')),
    current_balance REAL NOT NULL DEFAULT 0,
    currency TEXT NOT NULL DEFAULT 'INR',
    color_key TEXT,                                  -- palette key; null for a listed bank (colour comes from banks)
    account_suffix TEXT CHECK(account_suffix IS NULL OR (length(account_suffix) BETWEEN 3 AND 4 AND account_suffix NOT GLOB '*[^0-9]*')),
    card_suffixes TEXT NOT NULL DEFAULT '',          -- comma-separated 4-digit endings
    bank_code TEXT CHECK(bank_code IS NULL OR (length(bank_code) BETWEEN 2 AND 10 AND bank_code NOT GLOB '*[^A-Z0-9]*')),
    custom_bank INTEGER NOT NULL DEFAULT 0 CHECK(custom_bank IN (0, 1)),   -- no FK to banks: a custom code is never in the catalog
    display_order INTEGER NOT NULL DEFAULT 0,
    is_active INTEGER NOT NULL DEFAULT 1,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL,
    CHECK(type = 'BANK' OR (account_suffix IS NULL AND card_suffixes = '' AND bank_code IS NULL AND custom_bank = 0)),
    CHECK(custom_bank = 0 OR bank_code IS NOT NULL),
    CHECK(bank_code IS NULL OR custom_bank = 1 OR color_key IS NULL)
);

CREATE INDEX idx_accounts_user ON accounts(user_id);
CREATE UNIQUE INDEX idx_accounts_user_account_suffix ON accounts(user_id, account_suffix) WHERE account_suffix IS NOT NULL;
CREATE UNIQUE INDEX idx_accounts_one_cash_per_user ON accounts(user_id) WHERE type = 'CASH';
-- a listed bank's name comes from the catalog and may repeat; every other name is unique per user
CREATE UNIQUE INDEX idx_accounts_user_name ON accounts(user_id, name) WHERE bank_code IS NULL OR custom_bank = 1;

-- ============================================================
-- BANKS (seeded catalog; rows come from the repeatable R__banks.sql, there is no admin endpoint)
-- ============================================================
CREATE TABLE banks (
    code TEXT PRIMARY KEY CHECK(length(code) BETWEEN 2 AND 10 AND code NOT GLOB '*[^A-Z0-9]*'),
    name TEXT NOT NULL,
    display_order INTEGER NOT NULL,
    color_light TEXT NOT NULL CHECK(color_light GLOB '#[0-9A-F][0-9A-F][0-9A-F][0-9A-F][0-9A-F][0-9A-F]'),   -- as text on white
    color_dark TEXT NOT NULL CHECK(color_dark GLOB '#[0-9A-F][0-9A-F][0-9A-F][0-9A-F][0-9A-F][0-9A-F]'),     -- as text on #121212
    is_active INTEGER NOT NULL DEFAULT 1
);

-- ============================================================
-- CATEGORIES (seeded, user cannot delete system ones)
-- ============================================================
CREATE TABLE categories (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL UNIQUE,
    icon TEXT,
    is_system INTEGER NOT NULL DEFAULT 0,
    is_active INTEGER NOT NULL DEFAULT 1,
    is_internal INTEGER NOT NULL DEFAULT 0,
    display_order INTEGER NOT NULL DEFAULT 0
);

-- ============================================================
-- PLANNED AMOUNTS
-- ============================================================
CREATE TABLE planned_amounts (
    id TEXT PRIMARY KEY,
    user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    name TEXT NOT NULL,
    direction TEXT NOT NULL CHECK(direction IN ('EXPENSE','INCOME')),
    amount REAL NOT NULL CHECK(amount > 0),
    category_id TEXT NOT NULL REFERENCES categories(id),
    frequency TEXT NOT NULL CHECK(frequency IN (
        'DAILY','WEEKLY','FORTNIGHTLY','MONTHLY',
        'QUARTERLY','YEARLY','ONE_TIME'
    )),
    start_date TEXT NOT NULL,
    end_date TEXT,
    next_due_date TEXT NOT NULL,
    is_active INTEGER NOT NULL DEFAULT 1,
    icon TEXT,
    created_at TEXT NOT NULL
);

-- ============================================================
-- GOALS
-- ============================================================
CREATE TABLE goals (
    id                       TEXT      NOT NULL PRIMARY KEY,
    user_id                  TEXT      NOT NULL REFERENCES users(id),
    name                     TEXT      NOT NULL,
    target_amount            REAL      NOT NULL CHECK(target_amount > 0),
    account_id               TEXT      NOT NULL REFERENCES accounts(id),
    start_date               TEXT      NOT NULL,
    end_date                 TEXT      NOT NULL,
    current_progress         REAL      NOT NULL DEFAULT 0,
    monthly_savings_required REAL,
    display_order            INTEGER   NOT NULL DEFAULT 0,
    status                   TEXT      NOT NULL DEFAULT 'IN_PROGRESS' CHECK(status IN (
                                 'IN_PROGRESS','UPCOMING','COMPLETED','PAUSED'
                             )),
    is_active                INTEGER   NOT NULL DEFAULT 1,
    created_at               TIMESTAMP NOT NULL,
    updated_at               TIMESTAMP NOT NULL,
    UNIQUE(user_id, name)
);

CREATE INDEX idx_goals_user_status ON goals(user_id, status) WHERE is_active = 1;

-- ============================================================
-- TRANSACTIONS (the central table)
-- ============================================================
CREATE TABLE transactions (
    id TEXT PRIMARY KEY,
    user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    date TEXT NOT NULL,
    type TEXT NOT NULL CHECK(type IN (
        'FIXED_EXPENSE','VARIABLE_EXPENSE','INCOME',
        'LENDING','BORROWING','REPAYMENT','SETTLEMENT','TRANSFER'
    )),
    category_id TEXT NOT NULL REFERENCES categories(id),
    account_id TEXT NOT NULL REFERENCES accounts(id),
    to_account_id TEXT REFERENCES accounts(id),
    to_goal_id TEXT REFERENCES goals(id),
    amount REAL NOT NULL CHECK(amount > 0),
    notes TEXT,
    import_ref TEXT,
    merchant TEXT,
    merchant_key TEXT,                               -- the merchant, normalised (BR-34)
    source TEXT NOT NULL DEFAULT 'MANUAL' CHECK(source IN ('MANUAL','SMS')),
    financial_year TEXT NOT NULL,
    month INTEGER NOT NULL CHECK(month BETWEEN 1 AND 12),
    calendar_month INTEGER NOT NULL,
    calendar_year INTEGER NOT NULL,
    is_planned INTEGER NOT NULL DEFAULT 0,
    planned_amount_id TEXT REFERENCES planned_amounts(id),
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL,
    -- Transfer must always record a destination account. to_goal_id is optional
    -- extra metadata riding alongside it (set when that account was reached via
    -- a goal), not an alternative to it — see BR-05 and BR-07.
    CHECK(type != 'TRANSFER' OR to_account_id IS NOT NULL)
);

CREATE UNIQUE INDEX idx_transactions_user_import_ref ON transactions(user_id, import_ref) WHERE import_ref IS NOT NULL;
CREATE INDEX idx_transactions_user_merchant_key ON transactions(user_id, merchant_key) WHERE merchant_key IS NOT NULL;

-- ============================================================
-- TRANSACTION GOAL ALLOCATIONS (withdrawal ledger — v1.5.0, BR-19)
-- ============================================================
CREATE TABLE transaction_goal_allocations
(
    id             TEXT      NOT NULL PRIMARY KEY,
    transaction_id TEXT      NOT NULL REFERENCES transactions (id) ON DELETE CASCADE,
    goal_id        TEXT      NOT NULL REFERENCES goals (id),
    amount         REAL      NOT NULL CHECK (amount > 0),
    created_at     TIMESTAMP NOT NULL,
    UNIQUE (transaction_id, goal_id)
);

CREATE INDEX idx_tga_transaction ON transaction_goal_allocations (transaction_id);
CREATE INDEX idx_tga_goal ON transaction_goal_allocations (goal_id);

-- ============================================================
-- FINANCIAL YEARS
-- ============================================================
CREATE TABLE financial_years (
    id TEXT PRIMARY KEY,
    user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    label TEXT NOT NULL,
    start_date TEXT NOT NULL,
    end_date TEXT NOT NULL,
    is_active INTEGER NOT NULL DEFAULT 1,
    UNIQUE(user_id, label)
);

-- ============================================================
-- MONTH SUMMARIES (computed cache)
-- ============================================================
CREATE TABLE month_summaries (
    id TEXT PRIMARY KEY,
    user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    financial_year TEXT NOT NULL,
    month INTEGER NOT NULL,
    calendar_month INTEGER NOT NULL,
    calendar_year INTEGER NOT NULL,
    total_income REAL NOT NULL DEFAULT 0,
    total_expense REAL NOT NULL DEFAULT 0,
    balance REAL NOT NULL DEFAULT 0,
    balance_percentage REAL NOT NULL DEFAULT 0,
    total_debt REAL NOT NULL DEFAULT 0,
    total_savings REAL NOT NULL DEFAULT 0,
    savings_rate REAL NOT NULL DEFAULT 0,
    debt_income_ratio REAL NOT NULL DEFAULT 0,
    daily_expense_limit REAL NOT NULL DEFAULT 0,
    total_credit_bill REAL NOT NULL DEFAULT 0,
    total_outstanding REAL NOT NULL DEFAULT 0,
    is_dirty INTEGER NOT NULL DEFAULT 1,
    last_computed_at TEXT,
    UNIQUE(user_id, financial_year, month)
);

-- ============================================================
-- PERFORMANCE INDEXES
-- ============================================================
CREATE INDEX idx_transactions_user_date
    ON transactions(user_id, date DESC);

CREATE INDEX idx_transactions_user_calendar
    ON transactions(user_id, calendar_year, calendar_month);

CREATE INDEX idx_transactions_user_fy_month
    ON transactions(user_id, financial_year, month);

CREATE INDEX idx_transactions_account
    ON transactions(account_id);

CREATE INDEX idx_transactions_to_goal
    ON transactions(to_goal_id)
    WHERE to_goal_id IS NOT NULL;

CREATE INDEX idx_planned_next_due
    ON planned_amounts(user_id, next_due_date)
    WHERE is_active = 1;

CREATE INDEX idx_goals_user_status
    ON goals(user_id, status)
    WHERE is_active = 1;

CREATE INDEX idx_month_summaries_lookup
    ON month_summaries(user_id, financial_year, month);
```

---

## 5. Java Module Structure

```
com.mnyace
├── auth/
│   ├── AuthController.java           signin, refresh, logout — see invite/ for onboarding
│   ├── PasswordController.java       PUT /api/users/me/password
│   ├── AccountDeletionController.java DELETE /api/users/me
│   ├── AccountDeletionService.java   verify the password, then delete the user and everything held under them, see BR-31
│   ├── PasswordService.java          change password: verify, rate-limit, revoke every session, issue a fresh one
│   ├── SessionController.java        GET /api/sessions (list), DELETE /api/sessions/{id} (one device), DELETE /api/sessions (every device)
│   ├── SessionService.java           the caller's live sessions, one entry per sign-in
│   ├── SessionActivity.java          records a session's last activity, throttled, see BR-30
│   ├── SessionGate.java              which live sessions are active or restricted under the per-user limit, see BR-30
│   ├── ClientInfo.java               IP and user agent stored on a session
│   ├── AuthService.java
│   ├── AdminBootstrapRunner.java     Seeds the first ADMIN (email, password, first and last name) from env vars at startup
│   ├── RefreshTokenService.java      Thin orchestrator — hash, dispatch to Revoker/Issuer, nothing @Transactional
│   ├── RefreshTokenRevoker.java      Reuse-detection check + rotation, own transaction boundary — see BR-26
│   ├── RefreshTokenIssuer.java       Mints a new RefreshToken row — shared by sign-in and rotation
│   ├── RefreshTokenRepository.java
│   ├── SignInRequest.java            +deviceLabel (optional)
│   ├── RefreshRequest.java
│   ├── LogoutRequest.java
│   ├── AuthResponse.java             +refreshToken
│   ├── PasswordResetController.java  POST /auth/forgot-password, /auth/reset-password — public
│   ├── PasswordResetService.java     Code issue/verify, daily mail caps, sign-out-everywhere on success — see BR-29
│   ├── PasswordResetMailer.java      @Async send, so response time does not reveal whether an email has an account
│   ├── PasswordResetCodeHasher.java  HMAC of the code under a key derived from the JWT secret
│   ├── PasswordResetCleanupJob.java  Daily delete of reset rows older than 2 days
│   ├── PasswordResetRepository.java
│   ├── ForgotPasswordRequest.java
│   ├── ResetPasswordRequest.java
│   ├── UserRepository.java
│   ├── User.java                     @Entity
│   ├── RefreshToken.java             @Entity — see §3.12
│   └── PasswordReset.java            @Entity — see §3.13
│
├── invite/                           Invite-only onboarding (replaces open signup, v1.4.0)
│   ├── AdminInviteController.java    POST /api/admin/invites — JWT + ADMIN only
│   ├── InviteSignupController.java   POST /auth/invites/{token}/** — public
│   ├── InviteService.java            Token generation, OTP issue/verify/resend
│   ├── InviteRepository.java
│   ├── CreateInviteRequest.java
│   ├── InviteSignupRequest.java
│   ├── VerifyOtpRequest.java
│   ├── InviteResponse.java
│   ├── InviteResult.java
│   ├── InviteStatus.java             Enum: PENDING, AWAITING_OTP, COMPLETED
│   └── Invite.java                   @Entity
│
├── account/
│   ├── AccountController.java
│   ├── AccountService.java
│   ├── AccountRepository.java
│   ├── dto/
│   │   ├── CreateAccountRequest.java
│   │   └── AccountResponse.java
│   └── Account.java                  @Entity
│
├── transaction/
│   ├── TransactionController.java
│   ├── TransactionService.java              Balance updates, FY derivation, allocation resolution (v1.5.0)
│   ├── TransactionRepository.java
│   ├── GoalAllocationService.java           Withdrawal ledger read/write, free-balance math (v1.5.0)
│   ├── GoalAllocationDirection.java         Enum: INCREASE, DECREASE (v1.5.0)
│   ├── GoalAllocationItem.java               Record: goalId, amount — shared by create/update requests (v1.5.0)
│   ├── TransactionGoalAllocationRepository.java (v1.5.0)
│   ├── InsufficientFreeBalanceDetails.java  Structured 400 payload (v1.5.0)
│   ├── dto/
│   │   ├── CreateTransactionRequest.java    +goalAllocations (v1.5.0)
│   │   └── TransactionResponse.java         +goalAllocations breakdown (v1.5.0)
│   ├── Transaction.java              @Entity
│   └── TransactionGoalAllocation.java @Entity (v1.5.0)
│
├── planned/                          ← PHASE 2 — NOT built in MVP
│   ├── PlannedAmountController.java
│   ├── PlannedAmountService.java     Due date calculations
│   ├── PlannedAmountRepository.java
│   ├── dto/
│   │   ├── CreatePlannedAmountRequest.java
│   │   └── PlannedAmountResponse.java
│   └── PlannedAmount.java            @Entity
│
├── goal/
│   ├── GoalController.java
│   ├── GoalService.java              Progress tracking, reorder
│   ├── GoalRepository.java           +findByAccountIdAndActiveTrueAndStatusNotOrderByDisplayOrderAsc (v1.5.0, plural — see §3.8)
│   ├── GoalCreditService.java        creditedThisMonth(Goal) - shared with dashboard/, see BR-25
│   ├── dto/
│   │   ├── CreateGoalRequest.java
│   │   └── GoalResponse.java
│   └── Goal.java                     @Entity
│
├── analytics/
│   ├── AnalyticsController.java
│   ├── AnalyticsService.java         Aggregations, dirty-flag recompute
│   ├── MonthSummaryRepository.java
│   └── MonthSummary.java             @Entity
│
├── dashboard/
│   ├── DashboardController.java
│   ├── DashboardService.java         Assembles home screen payload
│   └── dto/
│       └── DashboardResponse.java
│
├── bank/
│   ├── BankController.java           GET /api/banks, cached for a day with an ETag, see BR-35
│   ├── BankRepository.java
│   ├── BankResponse.java             { code, name }
│   └── Bank.java                     @Entity
│
├── category/
│   ├── CategoryController.java
│   ├── CategoryRepository.java
│   └── Category.java                 @Entity
│
├── profile/
│   ├── ProfileController.java
│   ├── ProfileService.java
│   ├── dto/
│   │   └── UpdateProfileRequest.java
│   └── UserProfile.java              @Entity
│
├── llm/
│   ├── LLMController.java
│   ├── LLMService.java               Outbound HTTP to LLM API
│   └── dto/
│       ├── InsightRequest.java
│       └── InsightResponse.java
│
└── shared/
    ├── security/
    │   ├── ProdSecurityConfig.java / DevSecurityConfig.java
    │   ├── JwtUtil.java
    │   ├── JwtAuthFilter.java
    │   ├── JwtAuthEntryPoint.java
    │   ├── CorsConfig.java
    │   ├── ClientIp.java             Caller address from X-Forwarded-For — see BR-27
    │   ├── BaseController.java
    │   └── audit/
    │       ├── SecurityEvent.java    Catalogue of security events — see BR-28
    │       ├── SecurityEvents.java   Writes one JSON line per event
    │       └── RequestIdFilter.java  Server-generated id per request, also returned as X-Request-Id
    ├── health/
    │   └── HealthController.java     GET /api/health — public readiness check (touches the database)
    ├── email/
    │   └── EmailService.java         Invite, sign-up code and reset code emails (Brevo SMTP); Reply-To and the "Need help?" line use `app.support-email`
    ├── exception/
    │   ├── GlobalExceptionHandler.java
    │   ├── ApiException.java         +details field (v1.5.0); +badRequest(code, message, details) overload (v1.5.0)
    │   └── ApiErrorCodes.java        Constant codes for the few errors needing frontend branching, e.g. GOAL_ALLOCATION_SHORTFALL (v1.5.0)
    ├── dto/
    │   └── ApiResponse.java          Standard envelope for all responses; ApiError +details (v1.5.0)
    └── util/
        ├── FinancialYearUtil.java    Date → FY label, month number
        └── AppClock.java             "Today" pinned to Asia/Kolkata — see BR-25
```

---

## 6. Complete API Contract

**Paths.** Everything is served under `/api`, except `/auth/**` (public, no prefix); `GET /api/health` is public too. Throughout this document paths are written without the prefix (`GET /accounts` is `GET /api/accounts`); a few places, such as `/api/admin/invites`, show it in full.

### Standard Response Envelope

Every API response uses this wrapper — success or failure.

**Success:**
```json
{
  "success": true,
  "data": { },
  "message": "Operation successful",
  "warning": null,
  "info": null,
  "timestamp": "2024-06-14T09:41:00"
}
```
Both `warning` and `info` are omitted (`@JsonInclude NON_NULL`) whenever null — shown here only to name them together. They're deliberately separate fields, not one shared slot, because they mean different things to a frontend: `warning` is cautionary, worth surfacing prominently since there may be something to act on (e.g. BR-13's backdating notice). `info` is a neutral-to-positive side-effect notification with nothing to act on (e.g. BR-19/BR-20 releasing a no-longer-needed goal allocation back to free balance, or BR-23 capping a transfer's goal credit at the goal's remaining headroom). A single response can carry both at once — e.g. a backdated edit that also happens to release an allocation — which is exactly why they're independent.

**Error:**
```json
{
  "success": false,
  "error": {
    "code": "VALIDATION_ERROR",
    "message": "Amount must be greater than zero",
    "field": "amount"
  },
  "timestamp": "2024-06-14T09:41:00"
}
```

**Error, with structured details (v1.5.0 — see BR-19):**
```json
{
  "success": false,
  "error": {
    "code": "GOAL_ALLOCATION_SHORTFALL",
    "message": "This amount exceeds the account's free balance. Choose which goal(s) to draw the rest from.",
    "details": {
      "freeBalance": 93000,
      "shortfall": 107000,
      "availableGoals": [
        { "goalId": "uuid", "goalName": "Emergency Fund", "currentProgress": 20000 },
        { "goalId": "uuid", "goalName": "Vacation", "currentProgress": 35000 }
      ]
    }
  },
  "timestamp": "2024-06-14T09:41:00"
}
```
`details` is omitted (`@JsonInclude NON_NULL`, on both the outer error and the nested payload) on every other error — it exists only for this specific insufficient-free-balance case, so the client can render the allocation picker directly from the error rather than a second round trip.

All endpoints require `Authorization: Bearer {jwt}` except `/auth/**` and `GET /health`.

---

### Input Limits

Requests beyond these are refused with `400 VALIDATION_ERROR`: names up to 100 characters, color labels 30, transaction notes 250, amounts up to 13 integer digits and 2 decimal places (sums computed from stored amounts are rounded to 2 decimals, half-even, before they are returned), goal-allocation lists up to 50 entries, goal reorder up to 200 items. Page size is capped at 200. The unauthenticated bodies the rate limiter reads before authentication, `/auth/signin` and `/auth/reset-password`, are capped at 4 KB and answer `413` beyond that (BR-27).

### Auth

Self-registration is invite-only — there is no public "create an account" endpoint. A new `User` only ever comes into existence via the **Invites** flow below (or, for the very first account, `AdminBootstrapRunner` at startup). `/auth/**` stays fully `permitAll` even though it also covers the invite-acceptance and password-recovery endpoints, since every step of those flows happens before the person has a JWT to present.

#### POST /auth/signin
```json
{ "email": "nishant@example.com", "password": "SecurePass123!", "deviceLabel": "iPhone 15" }
```
`deviceLabel` is optional — free text, at most 100 characters (`400 VALIDATION_ERROR` beyond that), client-supplied, purely cosmetic (a future "active sessions" screen would display it; nothing in rotation or reuse-detection keys off it). Omitted or blank is fine; the `RefreshToken` row is simply created with `deviceLabel = null`.

Request header `X-Client-Platform: web` switches this endpoint (and `/auth/refresh`, `/auth/logout`, `/auth/invites/{token}/verify-otp`) into cookie mode. Absent, or any value other than `web`, is today's unchanged native/body behaviour. See BR-26 for why this split exists and why `web` is the only value that matters.

A correct password always signs in. A user may have at most `session.max-per-user` (2) active sessions; a sign-in beyond that still succeeds but its session is **restricted** until the user signs out of an older one, and the response carries `"sessionRestricted": true` (otherwise `false`). See BR-30.

**Response 200 (native — header absent/non-`web`):** same shape as the invite `verify-otp` response below
```json
{
  "data": {
    "token": "eyJhbGci...",
    "refreshToken": "aG3-t-xQC1_TP-TEIBbOkKNu3Gh8ead9JI8X5YmZsgA",
    "user": { "id": "uuid", "firstName": "Nishant", "lastName": "Kumar", "email": "nishant@example.com", "onboardingStep": 0 }
  }
}
```
**Response 200 (web — `X-Client-Platform: web`):** `refreshToken` is omitted from the body (`@JsonInclude NON_NULL`) and instead set as a cookie:
```json
{
  "data": {
    "token": "eyJhbGci...",
    "user": { "id": "uuid", "firstName": "Nishant", "lastName": "Kumar", "email": "nishant@example.com", "onboardingStep": 0 }
  }
}
```
```
Set-Cookie: refreshToken=aG3-t-xQC1_TP-TEIBbOkKNu3Gh8ead9JI8X5YmZsgA; Path=/auth; Max-Age=2592000; HttpOnly; Secure; SameSite=Strict
```
**401:** `INVALID_CREDENTIALS` — returned identically whether the email doesn't exist or the password is wrong. This is deliberate: a login endpoint that distinguishes "no such user" from "wrong password" via status code or message lets an anonymous caller enumerate registered emails. Both failure modes must be indistinguishable to the caller.
**413:** `PAYLOAD_TOO_LARGE` if the request body exceeds 4 KB (a signin body is an email, a password and a device label).
**429:** `TOO_MANY_REQUESTS` once either the requesting IP or the attempted email has exceeded its signin rate limit, whichever trips first. Carries a `Retry-After` header (seconds). See BR-27.

---

#### POST /auth/refresh
**Native (header absent/non-`web`):** `refreshToken` comes from the request body
```json
{ "refreshToken": "aG3-t-xQC1_TP-TEIBbOkKNu3Gh8ead9JI8X5YmZsgA" }
```
**Web (`X-Client-Platform: web`):** no body needed — `refreshToken` comes from the `refreshToken` cookie set by `/auth/signin` instead. A body is still accepted but ignored when the cookie is present.

Rotates the presented `refreshToken`: the old one is revoked, a new one is issued in its place (same `familyId`), and a fresh `token` (JWT, 15-minute lifetime) is returned alongside it. See BR-26 for the full rotation and reuse-detection design.

**Response 200:** same shape as `/auth/signin`, with `sessionRestricted` re-evaluated (native body, or web omitted-body + re-issued `Set-Cookie`, per the same platform header)
**401:** `UNAUTHORIZED`, message "Session expired. Please sign in again." — returned identically whether the token doesn't exist, has expired, was already used once before (reuse detected), or was rotated within the last 5 seconds (a duplicate request). As with `/auth/signin`'s generic `401`, these three causes are deliberately indistinguishable to the caller; see BR-26.
**429:** `TOO_MANY_REQUESTS` once the requesting IP has exceeded its refresh rate limit. Carries a `Retry-After` header (seconds). See BR-27.
**503:** `SERVICE_BUSY` if the database was momentarily locked by another writer. Carries `Retry-After: 1`; the request is safe to retry.

---

#### POST /auth/logout
**Native (header absent/non-`web`):** `refreshToken` comes from the request body
```json
{ "refreshToken": "aG3-t-xQC1_TP-TEIBbOkKNu3Gh8ead9JI8X5YmZsgA" }
```
**Web (`X-Client-Platform: web`):** no body needed — `refreshToken` comes from the cookie. The response additionally clears it (`Max-Age=0`) so a stale cookie can't be replayed after logout.

Deletes every `RefreshToken` row sharing the presented token's `familyId`, revoked ones included — i.e. logs out that one device, not every device the user is signed into elsewhere. The JWT of that device stops working at once as well, because its session no longer has a live refresh token; the user's other devices are unaffected. Signing out frees a slot under the session limit (BR-30).

**Response 200:** `{ "message": "Logged out successfully" }` — web also carries `Set-Cookie: refreshToken=; Path=/auth; Max-Age=0; HttpOnly; Secure; SameSite=Strict`

---

#### POST /auth/forgot-password — public
```json
{ "email": "newmember@example.com" }
```
Emails a 6-digit one-time code that is good for 15 minutes. It answers the same way whether or not the email has an account, and sends mail only when it does (BR-29).

**Response 200:** `{ "success": true, "message": "If an account exists for that email, a code has been sent." }`
**400:** `VALIDATION_ERROR` for a missing or malformed email.
**429:** `TOO_MANY_REQUESTS` with `Retry-After`, either from the per-IP limits or because the day's reset-email budget is used up, which applies to every email alike (BR-29, BR-27). A repeat request for the same email inside the 60-second cooldown, or past 3 requests that day, is still `200` and sends nothing.

#### POST /auth/reset-password — public
```json
{ "email": "newmember@example.com", "code": "482913", "newPassword": "NewPassword456!", "confirmNewPassword": "NewPassword456!" }
```
Sets the new password and signs the user out of every device. It does **not** sign them in: no tokens or cookies are returned, and the client sends them to sign-in. The new password follows the change-password rules: 8 to 72 characters and at most 72 UTF-8 bytes, matching its confirmation.

**Response 200:** `{ "success": true, "message": "Password reset. Please sign in with your new password." }`
**400:** `INVALID_OR_EXPIRED_CODE` for a wrong, expired, already used or unknown-email code, all with one message so a caller cannot tell which. `VALIDATION_ERROR` for a weak or over-long password, a mismatched confirmation, a malformed email, or a code that is not 6 digits; none of these spend a guess.
**429:** `TOO_MANY_REQUESTS` with `Retry-After` once the IP or the email has exceeded the reset limits (BR-27).

---

#### GET /sessions — requires JWT
Lists the caller's live sessions, most recently active first. A session is one sign-in on one device and stays a single entry across refreshes. Only the caller's own sessions are ever returned.

Each entry: `id` (the session id, the same value as the access token's `sid` claim), `deviceLabel` (what the client sent at sign-in; may be empty), `signedInAt`, `lastActiveAt` (the last authenticated request, accurate to about a minute; see BR-30), `ipAddress` and `userAgent` (where it signed in from; either may be null), `current` (true for the session making the request) and `restricted` (true for a session beyond the limit, see BR-30). Both timestamps are UTC instants in ISO-8601 form ending in `Z`, so clients show them in their own timezone.

**Response 200:** `{ "data": [ { "id": "…", "deviceLabel": "iPhone 15", "signedInAt": "2026-11-01T19:11:32Z", "lastActiveAt": "2026-11-01T19:11:32Z", "ipAddress": "203.0.113.7", "userAgent": "Mozilla/5.0 …", "current": true, "restricted": false } ] }`
**401:** missing or invalid access token

---

#### DELETE /sessions/{id} — requires JWT
Signs the caller out of one of their **other** devices: every `RefreshToken` row of that session is deleted, so the device's access token stops working at once and its refresh token no longer works. `{id}` is the `id` from `GET /sessions`.

**Response 200:** `{ "message": "Signed out of that device" }`
**400:** `CURRENT_SESSION` when `{id}` is the session making the request ("Use logout to sign out this device"); signing out the current device is `POST /auth/logout`, and signing out everywhere is `DELETE /sessions`.
**404:** `NOT_FOUND` when no live session of the caller has that id. A session that belongs to another user, one that never existed and one already signed out all get the same answer, so ids cannot be probed.
**401:** missing or invalid access token

---

#### DELETE /sessions — requires JWT
Signs the caller out of **every** device: all of their `RefreshToken` rows are deleted, across every `familyId`. Other users are never affected. It lives under `/api`, not `/auth`, because `/auth/**` is public and this must require a valid login. Web clients (`X-Client-Platform: web`) also get the refresh cookie cleared, as on logout.

The access token already issued stops working at once too, because the API rejects a token whose session has no live refresh token; no new one can be obtained without signing in again.

**Response 200:** `{ "message": "Signed out of all devices" }`
**401:** missing or invalid access token

---

#### PUT /users/me/password — requires JWT
```json
{ "currentPassword": "OldPassword123!", "newPassword": "NewPassword456!", "confirmNewPassword": "NewPassword456!", "deviceLabel": "iPhone" }
```
Changes the caller's password. `deviceLabel` is optional. The new password must be 8 to 72 characters (and at most 72 UTF-8 bytes, because BCrypt ignores anything beyond that), must match its confirmation, and must differ from the current one.

On success every refresh token of the user is revoked, so all other devices are signed out, and the caller receives a **fresh session** (new access token plus a new refresh token, as `/auth/signin` returns it; web clients get it as the cookie instead). Access tokens already issued to other devices stop working at once.

**Response 200:** same shape as `/auth/signin`.
**400:** `INVALID_CURRENT_PASSWORD` — deliberately a `400`, not a `401`: clients treat a `401` as an expired session and would sign the user out over a typo. Also `400` for a weak or over-long new password, a mismatched confirmation, or a new password equal to the current one.
**401:** missing or invalid access token.
**429:** `TOO_MANY_REQUESTS` after 5 attempts per user in 15 minutes (BR-27). Without a cap, someone holding a stolen access token could use the current-password check to test password guesses.

---

#### DELETE /users/me — requires JWT
```json
{ "password": "CurrentPassword123!" }
```
Permanently deletes the caller and everything held under them (BR-31). The current password is required again, so a stolen access token cannot delete the account.

**Response 200:** `{ "message": "Your account and data have been deleted" }`. Every session ends with it: the access token stops working at once, and web clients (`X-Client-Platform: web`) also get the refresh cookie cleared. The client should treat it as a sign-out.
**400:** `INVALID_CURRENT_PASSWORD` (a `400`, not a `401`, for the same reason as the password change) or a missing `password`.
**401:** missing or invalid access token.
**409:** `ADMIN_ACCOUNT_PROTECTED` — an `ADMIN` account cannot be deleted here.
**429:** `TOO_MANY_REQUESTS`, sharing the password-change limit of 5 attempts per user in 15 minutes (BR-27).

---

### Health

#### GET /health — public
Readiness check for clients that need to know whether the API is up again, for example after the "updating" reply below. No token is needed, and a stale token is ignored. It runs a trivial query, so `UP` means the API can reach its database, and it carries no version, stack or other details. The database answer is reused for 2 seconds, so a burst of calls touches the database at most once every 2 seconds and cannot compete with real requests for its connections. Every answer has `Cache-Control: no-store`.

**Response 200:** `{ "status": "UP" }`
**503:** `{ "status": "DOWN" }` — the database did not answer.
**429:** `TOO_MANY_REQUESTS` with `Retry-After` once the IP has exceeded the health limit (BR-27).

**While the API restarts**, the proxy in front of it answers `502`, `503` and `504` itself with `503`, `Retry-After: 30` and `{ "success": false, "error": { "code": "SERVICE_UNAVAILABLE", "message": "We're updating. Back in a minute." } }`. That reply carries the same CORS headers as the API, for the same origins as `cors.allowed-origins` in prod (a test keeps the two lists equal): `Access-Control-Allow-Origin` echoing the request origin, `Access-Control-Allow-Credentials: true`, `Access-Control-Expose-Headers: Retry-After, X-Request-Id` and `Vary: Origin`, so a browser lets the web app read it. An origin not on the list gets no CORS headers. A preflight `OPTIONS` from an allowed origin during the outage gets `204` with the API's allowed methods and headers and `Access-Control-Max-Age: 60`, so a cached preflight cannot outlive the outage.

---

### Invites

How a new `User` actually gets created. Three steps: an admin vouches for an email, the invited person proves their name/password intent, then proves they own the inbox via a 6-digit code. A read-only lookup sits alongside these so the frontend can confirm the invited email before any of that starts. See BR-18 for the full rule set. The three POST steps are rate-limited per IP (BR-27) and answer `429` beyond it.

#### POST /api/admin/invites — requires JWT + `ADMIN` role
```json
{ "email": "newmember@example.com" }
```
**Response 201:** the created invite (token included so it can be resent manually if the email bounces)
```json
{
  "data": {
    "id": "uuid",
    "email": "newmember@example.com",
    "token": "opaque-url-safe-token",
    "status": "PENDING",
    "expiresAt": "2026-09-12T10:00:00"
  }
}
```
An invite-email is sent immediately. If the workspace is already at or past `app.max-users`, the invite is still created (response carries a `warning` field) — the hard limit is enforced later, at OTP verification, not here (BR-18).
The email is trimmed and stored lowercase.
**409:** a user with that email already exists (matched case-insensitively). An expired or unfinished invite does not block a new one.

---

#### GET /auth/invites/{token} — public
Lets the frontend show "you're registering as `{email}`" before the person types anything, and lets it distinguish an already-used or expired invite from a fresh one without guessing from a generic error.
**Response 200:**
```json
{
  "data": {
    "id": "uuid",
    "email": "newmember@example.com",
    "token": "opaque-url-safe-token",
    "status": "PENDING",
    "expiresAt": "2026-09-12T10:00:00"
  }
}
```
Same response shape as invite creation above — deliberately reuses `InviteResponse` rather than a second DTO. Safe to leave unauthenticated for the same reason `signup`/`verify-otp`/`resend-otp` are: the token itself (32 random bytes) is the access control, and whoever has it already received it via an email addressed to them — this endpoint reveals nothing they don't already implicitly know.
**400:** invite expired (same as the other invite endpoints — see BR-18)
**404:** `Invite not found or expired` — the token doesn't exist, was removed when another invite for the same email was accepted, or its email has since got an account some other way. One answer for all three, so the response never reveals whether an email is registered. A `COMPLETED` invite still returns 200 with its status.

---

#### POST /auth/invites/{token}/signup — public
The invited person's first step after opening the emailed link — stages their details and triggers the OTP email. Does **not** create a `User` yet.
```json
{
  "firstName": "Nishant",
  "lastName": "Kumar",
  "password": "SecurePass123!",
  "confirmPassword": "SecurePass123!",
  "consentVersion": "2026-12-11",
  "adultConfirmed": true
}
```
`consentVersion` (at most 50 characters of letters, digits, `.`, `_`, `-`) and `adultConfirmed` are optional for now; the client sends them once the sign-up consent checkbox is on, and they become required after that (BR-31). `adultConfirmed: false` is refused.
**Response 200:** `{ "message": "Verification code sent to your email" }` — no token, no user object, because neither exists yet.
**400:** `VALIDATION_ERROR` — the password must be 8 to 72 characters and at most 72 UTF-8 bytes (BCrypt refuses to encode more and ignores the excess when matching), and must match `confirmPassword`. The same limits apply when changing a password. Also `400` when `adultConfirmed` is `false` or `consentVersion` is malformed.
**404:** `Invite not found or expired`, same as `GET /auth/invites/{token}`.
**409:** invite already used or awaiting a code.

---

#### POST /auth/invites/{token}/verify-otp — public
```json
{ "code": "482913", "deviceLabel": "iPhone 15" }
```
`deviceLabel` is optional: the name this device shows in `GET /api/sessions`, same as on `/auth/signin`.

**Response 200:** the `User` is created on success — same shape as `/auth/signin`, including the `X-Client-Platform: web` cookie split (omitted-body + `Set-Cookie` for web, body `refreshToken` for native)
```json
{
  "data": {
    "token": "eyJhbGci...",
    "refreshToken": "aG3-t-xQC1_TP-TEIBbOkKNu3Gh8ead9JI8X5YmZsgA",
    "user": { "id": "uuid", "firstName": "Nishant", "lastName": "Kumar", "email": "newmember@example.com", "onboardingStep": 0 }
  }
}
```
**401:** incorrect code (the guess is counted toward the 10-guess lifetime cap)
**400:** code expired, guess cap reached, or invite expired
**429:** `TOO_MANY_REQUESTS` once the requesting IP has exceeded the invite rate limit. See BR-27.
**409:** the workspace's `app.max-users` cap has been reached since the invite was created
**404:** `Invite not found or expired`, same as `GET /auth/invites/{token}`; checked before the guess is counted.

---

#### POST /auth/invites/{token}/resend-otp — public
No body. Issues a fresh code; the guess counter is not reset. Rate-limited to one call per 60 seconds per invite (BR-18).
**Response 200:** `{ "message": "A new code has been sent to your email" }`
**400:** invite not awaiting a code, invite expired, or still inside the cooldown window
**404:** `Invite not found or expired`, same as `GET /auth/invites/{token}`.

---

### Accounts

#### POST /accounts
```json
{
  "type": "BANK",
  "bankCode": "HDFC",
  "currentBalance": 35000.00,
  "currency": "INR",
  "accountSuffix": "3388",
  "cardSuffixes": ["8155"]
}
```
A bank that is not in the list is sent with `"customBank": true`, plus its own `bankCode` and a `name`:
```json
{ "type": "BANK", "customBank": true, "bankCode": "LCOOP", "name": "Local Co-operative Bank", "accountSuffix": "3388" }
```
`colorKey` is optional and is one of the app's colour names (BR-36); it is refused for a listed bank, and an account left without one is given a colour automatically. `bankCode` and `customBank` are optional and `BANK` only, and follow BR-35: for a listed bank the server sets `name` from the catalog and ignores any `name` sent. `accountSuffix` is required on a `BANK` account (a missing, `null` or blank value is `400 VALIDATION_ERROR`); `cardSuffixes` stays optional. See BR-33 for the digit rules and the `400` they return. A `BANK` account whose bank and digits match a deleted account returns `409 DELETED_ACCOUNT_EXISTS` (BR-33), with the deleted account's id in `details.accountId`. `type` must be `BANK` or `WALLET`: `CASH` returns `400` (`Type must be BANK or WALLET; every user already has a Cash account`), and the name `Cash` is already taken (`409`).  
**Response 201:** Full account object  
**Side effect:** If `currentBalance > 0`, auto-creates a `SETTLEMENT/Adjustment` transaction. This produces the "Current Balance / Adjustment" entries visible in the Figma Cash Flow list.  
**Side effect:** Increments `user.onboardingStep` to 1 if currently 0.

---

#### GET /accounts
**Query params:** `?type=BANK` · `?type=CASH` · `?type=WALLET` (optional — returns all types when absent)

Useful for filtering account dropdowns in various UI contexts (e.g. show only BANK accounts in a particular form).

```json
{
  "data": {
    "accounts": [
      { "id": "uuid", "name": "Cash", "type": "CASH", "currentBalance": 1250.00, "colorKey": "green", "colorLight": null, "colorDark": null, "bankCode": null, "customBank": false, "accountSuffix": null, "cardSuffixes": [], "goalLinked": false, "hasTransactions": true, "createdAt": "2026-11-01T04:30:00.000Z" },
      { "id": "uuid", "name": "Bank of India", "type": "BANK", "currentBalance": 3457.55, "colorKey": null, "colorLight": "#4B6CB7", "colorDark": "#5F7CBF", "bankCode": "BOI", "customBank": false, "accountSuffix": "3388", "cardSuffixes": ["8155"], "goalLinked": true, "hasTransactions": true, "createdAt": "2026-11-02T09:12:41.500Z" }
    ],
    "totalBalance": 38457.55
  }
}
```

`hasTransactions` is resolved the same way, in one query per request. `goalLinked` is resolved per request, not stored — for the list endpoint, every active goal for the user is fetched once and checked by account ID in memory, rather than one existence query per account, to avoid an N+1 as the account list grows.

**Deleted accounts.** `GET /accounts?deleted=true` returns the user's deleted accounts in the same shape (it combines with `?type=`); its `totalBalance` is not meaningful. The normal list never includes them.

#### POST /accounts/{id}/restore — no body. Re-activates a deleted account exactly as it was: balance, bank, colour, digits and history. It re-checks the digits and the name against the user's active accounts, because both are free while an account is deleted: `409 DIGITS_IN_USE` or `409 NAME_IN_USE`, naming the clash and never the digits, and the account stays deleted. A listed bank's name may repeat, so it never conflicts. `404` if the account is active, doesn't exist or isn't the caller's. A bank account deleted before this feature has no digits and still restores. **Response 200:** the full account object.

#### GET /accounts/{id} — same shape as a single entry above, including `goalLinked`.

#### PUT /accounts/{id} — name, colorKey, bankCode, customBank, accountSuffix, cardSuffixes, currentBalance (triggers BR-02's auto `SETTLEMENT/Adjustment`).

`accountSuffix` and `cardSuffixes` follow BR-33: omitted leaves a field unchanged, an explicit `null` on a `BANK` account is `400` (the digits can be replaced but not removed), and `cardSuffixes` replaces the whole list (`[]` clears it). `bankCode` and `customBank` follow BR-35: omitted leaves the bank unchanged, and switching to another listed bank renames the account. `createdAt` is never accepted. They are checked before anything is changed and never affect the balance or the goal-allocation flow below.

On the seeded Cash account only `currentBalance` can be edited: setting it records what cash the user holds today. A request that changes its `name`, `colorKey` or bank returns `400` (`The Cash account can only have its balance edited.`); resending the stored values unchanged is fine.

**`type` is fixed at creation** for every account: a `PUT` whose `type` differs from the stored one is `400` (`An account's type can't be changed; add a new account instead.`), and no account can become `CASH`. Resending the stored `type` is fine.

**Downward correction on a goal-linked account (v1.5.0 — see BR-20):**
```json
{
  "currentBalance": 20000,
  "goalAllocations": [
    { "goalId": "uuid-emergency-fund", "amount": 10000 },
    { "goalId": "uuid-vacation", "amount": 15000 }
  ]
}
```
`goalAllocations` is optional and only meaningful when the new `currentBalance` would drop below the account's total earmarked goal progress — omitted otherwise. If it's needed and omitted, `400` with the same structured `details` payload shown in §6's response envelope. Amounts must sum to *exactly* the shortfall (not just cover it), each must be strictly positive, and a `goalId` can't repeat within the list — all three are rejected with `400`. Supplying it when it isn't actually needed doesn't error; the update still succeeds, with an `info` message in the response (not `warning` — see §6) explaining that the selection wasn't used. See BR-20 for the full guard.

#### DELETE /accounts/{id} — soft delete: the account leaves the normal list, and its transactions stay as history, still labelled with its bank and digits. It keeps its balance, bank, digits and name so it can be restored (below); while it is deleted its digits and name are free for another account. `400` while the account is linked to an active, non-completed goal, and the Cash account can't be deleted (`400`). A deleted account is `404` for `PUT /accounts/{id}`, as the account of a new transaction, and as a goal's account; editing or deleting its existing transactions still works. Messages that name an account add its digits (`State Bank of India (3388)`), since accounts at one bank share a name.

---

### Transactions

**Period filtering — `GET /transactions` and `GET /analytics/cashflow-summary` (v1.5.0):** both endpoints share the same period-filtering contract, documented once here rather than twice below.

`GET /analytics/cashflow-summary` originally planned a three-mode query surface — `MONTHLY`/`WEEKLY` resolved server-side from a single `anchor` date, plus `CUSTOM` for an explicit `from`/`to`. A separate gap then surfaced: `GET /transactions` had no way to filter by week at all, only `calendarYear`/`calendarMonth` or `financialYear`/`financialMonth`. Designing the same mode/anchor model for transactions is what exposed the problem — `MONTHLY`/`WEEKLY` mode-resolution wasn't earning its place. Unlike `calendarYear`/`calendarMonth` or `financialYear`/`financialMonth` (real FY-math and skip-to-nearest-period navigation live behind those), a week or month boundary is a one-line client-side computation with no business rule attached. Keeping it server-side meant maintaining "what defines a period" in two places (`AnalyticsService` and a near-identical planned copy for transactions) that would have to agree forever, and — worse — under the mode/anchor model neither endpoint could offer smart prev/next navigation for `WEEKLY` the way `calendarYear`/`calendarMonth` already does, so the client had to drive period-shifting itself regardless. Once the client's already doing that arithmetic, having the backend also resolve `MONTHLY`/`WEEKLY` from an anchor added a second, subtly different definition of "period" with no real benefit.

Collapsed to a single, explicit `from`/`to` on both endpoints — both required, validated `from <= to`, no `mode` or `anchor` concept anywhere. Period shape (this week, this month, a custom range) is now entirely frontend-owned; the backend only ever answers "give me this exact date range." `GET /transactions` keeps `calendarYear`/`calendarMonth` and `financialYear`/`financialMonth` exactly as they were — those still carry real backend logic a client shouldn't reimplement — and a request combining `from`/`to` with either legacy pair on `GET /transactions` is rejected with `400` rather than silently picking one, since the schemes are ambiguous together, not additive (`GET /analytics/cashflow-summary` never had the legacy pair, so no such conflict is possible there). `TransactionSpecifications` gained `inDateRange(from, to)`, an inclusive-both-ends date filter, alongside the existing calendar/FY specifications. The idea of also embedding these KPIs directly inside `GET /transactions`'s response (so a single call returns both the list and its aggregate) was raised and deliberately shelved during this same investigation — parked for if/when a dedicated performance-metrics feature needs both the rows and their aggregate in one round trip.

---

#### POST /transactions
Three request shapes depending on the tab selected in the Add Entry form.

**Expense:**
```json
{
  "type": "VARIABLE_EXPENSE",
  "date": "2024-06-14",
  "amount": 919.19,
  "categoryId": "cat-12",
  "accountId": "uuid-maxis",
  "notes": "Vijetha"
}
```

**Income:**
```json
{
  "type": "INCOME",
  "date": "2024-06-14",
  "amount": 50000.00,
  "categoryId": "cat-20",
  "accountId": "uuid-maxis",
  "notes": "Salary"
}
```

**Transfer to account:**
```json
{
  "type": "TRANSFER",
  "date": "2024-06-14",
  "amount": 5000.00,
  "categoryId": "cat-01",
  "accountId": "uuid-maxis",
  "toAccountId": "uuid-india-bank",
  "notes": "Monthly transfer"
}
```

**Transfer to goal:**
```json
{
  "type": "TRANSFER",
  "date": "2024-06-14",
  "amount": 10000.00,
  "categoryId": "cat-27",
  "accountId": "uuid-maxis",
  "toGoalId": "uuid-emergency-fund",
  "notes": "Emergency Fund"
}
```

**Imported from a bank SMS (BR-34):** any shape above also accepts two optional fields.
```json
{
  "type": "VARIABLE_EXPENSE",
  "date": "2024-06-14",
  "amount": 919.19,
  "categoryId": "cat-12",
  "accountId": "uuid-maxis",
  "importRef": "9f2c…e1",
  "merchant": "SWIGGY 1234",
  "source": "SMS"
}
```
`merchant` is optional: at most 100 characters (`400` beyond that), trimmed, and blank counts as absent. It is stored with a normalised key so the category the user picks can be offered again (see `GET /transactions/merchant-categories`); it is never returned and `PUT` cannot change it.

`importRef` is at most 64 characters and unique per user: a repeat returns `409 DUPLICATE_IMPORT` (details carry the existing `transactionId`) and creates nothing, so re-reading an SMS is safe. `source` is `MANUAL` or `SMS`, `MANUAL` when omitted; any other value returns `400`.

**Transfer withdrawing from a goal-linked account, exceeding free balance (v1.5.0 — see BR-19):**
```json
{
  "type": "TRANSFER",
  "date": "2026-09-14",
  "amount": 15000.00,
  "categoryId": "cat-01",
  "accountId": "uuid-axis-bank",
  "toAccountId": "uuid-backup",
  "goalAllocations": [
    { "goalId": "uuid-emergency-fund", "amount": 10000.00 },
    { "goalId": "uuid-vacation", "amount": 5000.00 }
  ]
}
```
`goalAllocations` is optional and only meaningful for a TRANSFER whose source account is goal-linked — regardless of where the money is going, including a TRANSFER funding a goal elsewhere via `toGoalId`; the source account's own earmarked goals need protecting either way (see BR-19). Omitted or `[]` means "fund entirely from free balance"; if the amount exceeds free balance, `400` with the structured `details` payload shown above rather than accepting the request. Every `amount` in the list must be strictly positive and every `goalId` unique within it — both rejected with `400` — the same two item-level guards `PUT /accounts/{id}`'s `goalAllocations` enforces, since both endpoints validate through the same shared type and method.

**Response 201:** Full transaction object with derived fields. May include optional `warning` field (see BR-13):
```json
{
  "data": {
    "id": "uuid",
    "date": "2024-06-14",
    "type": "VARIABLE_EXPENSE",
    "category": { "id": "cat-12", "name": "Groceries", "icon": "🛒" },
    "account": { "id": "uuid", "name": "MAXIS Bank", "colorKey": null, "colorLight": "#0B3A6F", "colorDark": "#1B7CE8", "bankCode": "HDFC", "accountSuffix": "3388" },
    "amount": 919.19,
    "displayAmount": "-₹919.19",
    "notes": "Vijetha",
    "financialYear": "FY24-25",
    "month": 3,
    "planned": false,
    "plannedAmountId": null,
    "goalAllocations": []
  },
  "warning": "This transaction is dated before your account was set up (2026-08-08). Your opening balance reflects your balance as of setup date — consider updating it if needed."
}
```

`warning` is absent (`@JsonInclude NON_NULL`) on normal transactions. Only appears when BR-13 condition is met. Frontend shows it as a toast notification — once per account per session, not on every backdated transaction.

`goalAllocations` (v1.5.0) is always present, `[]` when nothing was drawn from a goal — see BR-19.

**Side effects on every POST:**
1. Update `account.currentBalance` (debit source, credit destination for transfers)
2. Update `goal.currentProgress` if `toGoalId` set (BR-07), or via the allocation ledger for a withdrawal (BR-19)
3. Set `month_summaries.is_dirty = true` for the affected month (BR-06)
4. Auto-advance `planned_amounts.next_due_date` if `is_planned = true` (Phase 2)

---

#### GET /transactions
Powers the Cash Flow list with date grouping. Pageable — defaults to `size=100`, sorted `date,desc`, when the caller supplies neither.

**Query params:**
```
calendarYear=2026&calendarMonth=8       filter by calendar month/year
financialYear=FY26-27&financialMonth=5  filter by financial year/month (1=April..12=March)
from=2026-07-27&to=2026-08-02           filter by an explicit inclusive date range (added v1.5.0)
flowType=INCOME|EXPENSE                 filter by cash-flow direction, independent of the above
page=0&size=100                         0-indexed page, size defaults to 100 and is capped at 200
sort=date,desc                          optional override of the default sort
```

`sort` follows Spring Data's standard `property,direction` convention — direction is embedded in the same param, not a separate `direction` param (a bare `direction=DESC` alongside `sort=date` is silently ignored; Spring falls back to ascending). Repeat `sort` to order by more than one field, each with its own direction, e.g. `sort=type,asc&sort=date,desc`. Defaults to `date,desc` when omitted.

Exactly one filtering scheme may be used per request — `calendarYear`/`calendarMonth`, `financialYear`/`financialMonth`, or `from`/`to` — never two at once (`400` if you do). None supplied means an unfiltered listing across all of the user's transactions — still paginated the same way. `flowType` composes with any one period filter (or with none) since it's an orthogonal axis, not a fourth alternative alongside the period schemes.

**`from`/`to` (added v1.5.0):** a general-purpose, inclusive-both-ends date-range filter, added alongside — not in place of — the two period pairs above. `calendarYear`/`calendarMonth` and `financialYear`/`financialMonth` stay because they carry real backend logic a client shouldn't have to reimplement (FY derivation, the smart-skip `previousPeriod`/`nextPeriod` navigation below); `from`/`to` exists for everything else — a week, a custom range, whatever the UI needs next — where the backend has no business rule to contribute beyond filtering by the exact dates it's given. Both `from` and `to` must be supplied together (`400` if only one is present), and `from` must not be after `to` (`400` otherwise). See "Period filtering — `GET /transactions` and `GET /analytics/cashflow-summary`" just above (start of this Transactions section) for why this replaced an earlier, more complex `mode`/`anchor` design that would have applied to this endpoint too.

`flowType` is a grouping over `TransactionType`, not a raw type value — `INCOME` maps to the single `INCOME` type; `EXPENSE` maps to `FIXED_EXPENSE`, `VARIABLE_EXPENSE`, `LENDING`, `BORROWING`, `REPAYMENT`. `TRANSFER` and `SETTLEMENT` are deliberately excluded from both — they're money movement and balance corrections, not real income or spending, matching how Dashboard already buckets `TRANSFER` separately as "savings." A transaction of either excluded type simply won't appear when `flowType` is set, and only shows up in the unfiltered listing.

`previousPeriod`/`nextPeriod` respect whichever `flowType` is active — the resolved target is always a period that has at least one transaction matching the current `flowType`, so the frontend's arrow never lands on an empty filtered screen. Neither field is ever populated for a `from`/`to` request (see below) — there's no adjacent-period concept for an arbitrary range; the client already knows how to compute its own next range for navigation.

**Response 200:**
```json
{
  "data": {
    "transactions": {
      "content": [ ... ],
      "page": 0,
      "size": 100,
      "totalElements": 47,
      "totalPages": 1,
      "hasNext": false
    },
    "previousPeriod": { "calendarYear": 2026, "calendarMonth": 6 },
    "nextPeriod": null
  }
}
```

`previousPeriod`/`nextPeriod` are present only when `calendarYear`/`calendarMonth` or `financialYear`/`financialMonth` are supplied — absent entirely (not `null`) on the unfiltered listing and on a `from`/`to` request alike, since neither has an "adjacent period" concept. Each shape matches whichever lens is active: `{ calendarYear, calendarMonth }` for a calendar-filtered request, `{ financialYear, financialMonth }` for an FY-filtered one — never both on the same object.

**Smart-skip, not merely adjacent:** these were originally booleans (`hasPreviousMonthData`/`hasNextMonthData`) checking only the literally-adjacent month. That broke the moment BR-13's backdating let a user log a transaction several months back while the months in between stayed empty — the arrow would disable at the first empty month and the earlier data would become unreachable through the UI, even though it was still sitting in the database. `previousPeriod`/`nextPeriod` instead resolve to the *nearest period that actually has data*, skipping empty gaps automatically — `null` means genuinely nothing further in that direction, not "the adjacent period happens to be empty."

**Calendar lens** resolves this in one indexed query — `calendarYear`/`calendarMonth` are plain integers, so the boundary (`date < firstDayOfCurrentMonth` / `date > lastDayOfCurrentMonth`) is unambiguous, and the nearest transaction on the correct side of that boundary already carries the target `calendarYear`/`calendarMonth` as denormalized fields.

**FY lens** resolves this differently, deliberately: converting a `financialYear` label like `FY26-27` back into an absolute calendar boundary means guessing which century its two-digit year belongs to — real but avoidable complexity for a personal app. Instead, it steps financial-month by financial-month (reusing `FinancialYearUtil.previous`/`next`) checking for data at each step, capped at 24 steps (2 years either direction) as an explicit, generous bound rather than an unbounded walk.

---

#### GET /transactions/available-periods
Powers a year-based month picker on the Cash Flow screen — calendar lens only (the FY lens keeps arrow-only navigation via `previousPeriod`/`nextPeriod` above; no picker for it). Returns every year and month that has at least one transaction, unfiltered by `flowType` — this endpoint only answers "does this month have any data at all," not "does it have data matching the currently-applied type filter."

**Response 200:**
```json
{
  "data": {
    "years": [2026, 2025],
    "monthsByYear": {
      "2026": [8, 6],
      "2025": [12, 11, 6]
    },
    "earliestTransactionDate": "2025-06-03"
  }
}
```

`years` and each year's month list are both already `DESC` (most recent first) — no client-side sorting needed. The endpoint deliberately returns the full years+months structure in one response rather than accepting a `?year=` param and fetching per year: for a single-user personal app the total data volume is small, so one payload avoids a round trip every time the user switches year tabs. "Default to current year" is a frontend concern — the client already knows what year "today" is and doesn't need the backend to say so; if the current year genuinely has no transactions yet, it's simply absent from `years`, and the picker's default view is correctly an empty month grid.

**`earliestTransactionDate` (added v1.5.0) — the shared back-navigation boundary for `from`/`to` requests:** a single `MIN(date)` across the user's transactions (`TransactionRepository.findEarliestDate`), `null` for a brand-new user with none yet. This exists specifically for the `from`/`to` query model on both `GET /transactions` and `GET /analytics/cashflow-summary` (see "Period filtering" above), which deliberately has no smart-skip navigation of its own — the frontend needs *some* signal for "how far back can the user go" before it starts requesting empty weeks. One shared fact serves both endpoints without duplication: `GET /analytics/cashflow-summary` has no data independent of the `transactions` table, so there's no separate "earliest date analytics has" to compute — it's definitionally the same value. The frontend's period-navigator fetches this once (cached, not refetched per navigation step) and uses it two ways: gating the back arrow directly (disable once the next `from`/`to` window would end before this date), and, for a week-list picker built per available month, truncating the week list for the earliest available month at this exact date rather than at the month's calendar start — `monthsByYear` only proves a month has *some* data, not that every week within it does.

#### GET /transactions/merchant-categories
The category the user most often gives each merchant, so the app can preselect a whole scan of imported SMS with one call (BR-34).

**Query params (all optional):** `flowType` (`INCOME` or `EXPENSE`, as on `GET /transactions`: only transactions of that flow are counted) and `limit` (default 500, capped at 1000; merchants come most recently used first).
```json
{
  "data": {
    "merchantCategories": [
      { "merchant": "SWIGGY", "merchantKey": "SWIGGY", "categoryId": "cat-12", "count": 14 }
    ]
  }
}
```
`merchantKey` is what the app matches on; `merchant` is the most recently stored spelling, for display only. `count` is how many of the user's transactions chose `categoryId`. Only the signed-in user's own transactions are read.

#### GET /transactions/{id}
Response includes `goalAllocations` (v1.5.0), same shape as the list endpoint.

#### PUT /transactions/{id} — corrects `amount`, `category`, `date`, and `notes` for any transaction type except `SETTLEMENT`, which rejects the request outright (`400` — see BR-11). Never changes `type`, `accountId`, `toAccountId`, or `toGoalId` — see §3.6 Immutability. For a TRANSFER, reverses the old effect on both the source and destination account (and goal progress — arriving via `toGoalId` or leaving a goal-linked source account, see BR-07) before reapplying with the new values — see BR-03, BR-05, BR-07. If `date` is changing to one more than 7 days before the account's setup date, the same backdating `warning` BR-13 returns on create is also returned here.

**Optional `goalAllocations` on PUT (v1.5.0):** for a TRANSFER, or any other type whose amount change affects the balance invariant, resolved via BR-19's four-tier reconciliation. Response may include an `info` message (distinct from `warning` — see §6) when tier 3 releases a no-longer-needed allocation back to free balance.

#### DELETE /transactions/{id}?confirm=false — reverses all balance and goal side effects, both source and destination account for TRANSFER — see BR-03. For a withdrawal carrying goal allocations, also reverses its `transaction_goal_allocations` rows and the corresponding goals' `currentProgress`, fully, before checking the resulting state against the account's earmarked total — see BR-19's deletion ordering. Rejects `SETTLEMENT` outright (`400` — see BR-11). `confirm=true` proceeds past a goal-shortfall refusal that would otherwise block the delete (never past a hard-ceiling one) — see BR-19.

`POST /transactions` additionally rejects a TRANSFER whose destination resolves to the same account as the source (`400`, whether reached via `toAccountId` or `toGoalId`) — see BR-15.

Both `POST /transactions` and `PUT /transactions/{id}` reject any `date` later than today (`400`) — see BR-16.

---

### Planned Amounts

#### POST /planned-amounts
```json
{
  "name": "House Rent",
  "direction": "EXPENSE",
  "amount": 10000.00,
  "categoryId": "cat-25",
  "frequency": "MONTHLY",
  "startDate": "2024-07-05",
  "endDate": null,
  "icon": "🏠"
}
```
**Response 201:** Includes computed `nextDueDate` and `daysUntilDue`  
**Side effect:** Increments `user.onboardingStep` to 2 if currently 1.

---

#### GET /planned-amounts
**Query params:** `direction=EXPENSE` · `direction=INCOME` · `upcoming=true`

```json
{
  "data": {
    "items": [
      {
        "id": "uuid",
        "name": "House Rent",
        "direction": "EXPENSE",
        "amount": 10000.00,
        "category": { "name": "Rent", "icon": "🏠" },
        "frequency": "MONTHLY",
        "nextDueDate": "2024-08-05",
        "daysUntilDue": 15,
        "displayDue": "5 August"
      },
      {
        "id": "uuid",
        "name": "Netflix",
        "direction": "EXPENSE",
        "amount": 199.00,
        "category": { "name": "Subscriptions", "icon": "🔔" },
        "frequency": "MONTHLY",
        "nextDueDate": "2024-07-22",
        "daysUntilDue": 7,
        "displayDue": "in 7 days"
      }
    ]
  }
}
```

`displayDue` logic: if `daysUntilDue <= 30` → "in X days", else → actual date string

#### PUT /planned-amounts/{id}
#### DELETE /planned-amounts/{id}

---

### Goals

#### POST /goals
```json
{
  "name": "Emergency Fund",
  "targetAmount": 100000.00,
  "accountId": "uuid-india-bank",
  "startDate": "2024-05-01",
  "endDate": "2025-04-01"
}
```

`startDate` and `endDate` must both be today or later, and must clear a 1-month gap (calendar months, day-of-month ignored — see BR-21).

**Response 201:**
```json
{
  "data": {
    "id": "uuid",
    "name": "Emergency Fund",
    "targetAmount": 100000.00,
    "account": { "id": "uuid", "name": "India Bank", "colorKey": null, "colorLight": "#4B6CB7", "colorDark": "#5F7CBF", "bankCode": "BOI", "accountSuffix": "3388" },
    "startDate": "2024-05-01",
    "endDate": "2025-04-01",
    "currentProgress": 0.00,
    "progressPercentage": 0.0,
    "plannedMonthlySavings": 9090.91,
    "currentMonthlySavingsRequired": 9090.91,
    "monthsRemaining": 11,
    "isBehindSchedule": false,
    "savedThisMonth": 0.00,
    "status": "IN_PROGRESS"
  }
}
```

`plannedMonthlySavings` = `targetAmount / totalMonths` (startDate to endDate) — frozen at creation, ignores progress entirely. `currentMonthlySavingsRequired` = `max(0, (targetAmount - currentProgress + creditedThisMonth) / monthsRemaining - creditedThisMonth)`, recomputed from today on every read. The two start out equal and diverge the moment any progress is made; once `currentMonthlySavingsRequired` overtakes `plannedMonthlySavings`, `isBehindSchedule` flips `true` — see BR-21 and BR-25.
**Side effect:** Increments `user.onboardingStep` to 3 if currently 2.

---

#### GET /goals
```json
{
  "data": [ { ...GoalResponse, "isUpcoming": false, "isBehindSchedule": false }, { ...GoalResponse, "isUpcoming": true, "isBehindSchedule": false } ]
}
```

`data` is a flat array of `GoalResponse` (the goal-level `totalGoalSavings`/`monthlyTarget`/`savedThisMonth` aggregate lives on `GET /dashboard` instead, not here).

**Query params:** `status=IN_PROGRESS` · `status=COMPLETED` — any other value (including a typo or wrong case) is rejected with `400` rather than silently returning an empty list. `status=IN_PROGRESS` results are ordered ongoing-before-upcoming, `displayOrder` breaking ties within each group — see BR-24.

#### GET /goals/{id}

#### PUT /goals/{id} — `{ name?, targetAmount?, accountId?, endDate? }`
`startDate` is not accepted — immutable once created. `endDate` may move in either direction, subject to the same today-or-later and 1-month-gap checks as creation — see BR-21. `accountId` may only change while `currentProgress` is `0` (BR-21). `targetAmount` cannot drop below `currentProgress`. Changing `targetAmount` or `endDate` re-baselines `plannedMonthlySavings` from the (unchanged) `startDate` to the (possibly new) `endDate` — a deliberate re-plan, not a live recalculation. Rejected outright (`400`) once `status` is `COMPLETED` — see BR-22.

#### DELETE /goals/{id} — soft delete

#### PUT /goals/reorder — `[{ "id": "uuid", "displayOrder": 1 }, ...]`

#### POST /goals/{id}/complete — marks a goal `COMPLETED`. Only allowed once `currentProgress >= targetAmount` (`400` otherwise, naming the remaining amount) — confirms the goal was reached, not a way to close it out early. Rejects if already `COMPLETED`. See BR-22.

#### POST /goals/{id}/reopen — reverts a `COMPLETED` goal to `IN_PROGRESS` (e.g. completed by mistake). `400` if the goal isn't currently `COMPLETED`. See BR-22.

---

### Dashboard

#### GET /dashboard
Single endpoint — assembles everything the Home screen needs in one call.

```json
{
  "data": {
    "user": {
      "firstName": "Nishant",
      "onboardingStep": 3,
      "motivationalQuote": "You can make money two ways, make more or spend less."
    },
    "balance": {
      "totalAvailableBalance": 35000.00,
      "balancePercentage": 94,
      "monthlyTarget": 22500.00,
      "savedThisMonth": 0.00,
      "savingsMessage": "You can save ₹22,500 today!"
    },
    "accounts": [
      { "id": "uuid", "name": "Cash", "currentBalance": 1250.00, "type": "CASH", "colorKey": "green", "colorLight": null, "colorDark": null, "bankCode": null, "customBank": false, "accountSuffix": null, "createdAt": "2026-11-01T04:30:00.000Z" },
      { "id": "uuid", "name": "Bank of India", "currentBalance": 3457.55, "type": "BANK", "colorKey": null, "colorLight": "#4B6CB7", "colorDark": "#5F7CBF", "bankCode": "BOI", "customBank": false, "accountSuffix": "3388", "createdAt": "2026-11-02T09:12:41.500Z" }
    ],
    "lastEntries": [
      {
        "id": "uuid",
        "notes": "Vijetha",
        "category": { "name": "Groceries", "icon": "🛒" },
        "account": { "name": "MAXIS Bank", "colorKey": null, "colorLight": "#0B3A6F", "colorDark": "#1B7CE8", "bankCode": "HDFC", "accountSuffix": "3388" },
        "displayAmount": "-₹919.19",
        "date": "2024-06-14"
      }
    ],
    "onboardingChecklist": {
      "accountsAdded": true,
      "plannedAmountsAdded": true,
      "goalsAdded": false
    }
  }
}
```

**`balancePercentage` — what it actually represents:** `totalAvailableBalance ÷ (totalIncomeThisMonth + openingBalanceThisMonth) × 100` (§7), or `null` when that denominator is zero (no data yet to compute a ratio against — not the same as "critically low"). This is deliberately a **solvency / safety-margin indicator** — "how large is your total balance relative to what came into the system this month" — not a bounded, monthly-depleting gauge. It routinely reads above 100%, because the numerator (`totalAvailableBalance`) is the user's full accumulated balance across every account and every past month, while the denominator is only this month's inflow. It is a direct port of the original Excel template's `TOTAL BALANCE` header cell (`=D3/B3`), inherited unchanged because the underlying question — "am I running dangerously thin relative to what I've brought in this month" — is the same one the original spreadsheet was built to answer, and the thresholds below were already tuned by hand against real spending before this app existed.

**`openingBalanceThisMonth` — the onboarding-day fix:** `totalIncomeThisMonth` alone is `0` on the day a user first adds accounts, since an opening balance is a `SETTLEMENT`, not `INCOME` — so a user who just funded ₹60,000 across two accounts would otherwise see `0%` (reading as critically low, under the bands below) despite having real money and no expenses yet. The fix sums this month's `SETTLEMENT` transactions filtered specifically to the `Opening Balance` category (`cat-35`, BR-01/BR-17) — never `Adjustment` (`cat-02`, BR-02) — and adds that to `totalIncomeThisMonth` as the denominator. Because BR-01 only ever fires once per account, this term is naturally `0` in every month after the account's creation month, so the formula quietly reduces back to plain `totalBalance ÷ totalIncomeThisMonth` once onboarding is behind the user — no ongoing special-casing needed.

`balancePercentage` display bands (frontend-owned, Angular), carried over from the Excel template's conditional formatting on that same cell: **> 30% healthy (green)** · **20–30% caution (amber)** · **≤ 20% low (red)**. A `null` value (denominator still zero) is a distinct fourth state — "not enough data yet," not a color band at all. Deliberately *not* modelled as a phone-style "low power mode" that drains from 100% to 0% over the month — that shape belongs to a different metric (`dailyExpenseLimit`, §7 — a live, shrinking safe-to-spend figure), not to this one. Considered and rejected: reworking `balancePercentage` itself into a bounded per-month depletion gauge — rejected because it would replace a validated, already-battle-tested solvency signal with an unrelated metric wearing the same name.

**`monthlyTarget` — sum of live per-goal pace before this month's credit, not the frozen plan:** `Σ (currentMonthlySavingsRequired + creditedThisMonth)` across the user's non-`COMPLETED` goals, excluding any goal still `isUpcoming` (its start date hasn't arrived, so it owes nothing yet). This is the month's full pace target, so `savedThisMonth` is subtracted from it exactly once, in `savingsMessage`; `currentMonthlySavingsRequired` alone is already net of this month's credit (BR-25), and using it here would count the same deposit twice. Built by running each goal through the same `GoalResponse.from(goal, creditedThisMonth)` pipeline the Goals screen uses, via the shared `GoalCreditService` (§5, BR-25) — not a separately maintained formula, so the two screens can't silently drift apart. Unlike the frozen `plannedMonthlySavings`, it rises when a goal falls behind.

**`savedThisMonth` — goal contributions, net of the same month's withdrawals (corrected, v1.5.0):** starts from the same gross figure as before — `TRANSFER` transactions with `toGoalId` set, in the current calendar month; a plain account-to-account transfer still doesn't count, since it was never a savings action — but that gross figure is no longer the final answer. It is now reduced by `GoalAllocationService.sumWithdrawalsByCalendarMonth`, the same allocation-ledger sum BR-19/BR-20 write to. **This was a known gap the original v1.4.0 note explicitly flagged and deferred** ("deliberately not netted against any BR-07 goal withdrawals in the same month; that would be a different, distinct metric if ever needed later") — the goal allocation ledger shipping in v1.5.0 is exactly that "if ever needed later" moment: a BR-19 withdrawal transfer or a BR-20 balance correction in the same month now visibly reduces `savedThisMonth`, instead of the metric silently reporting money that was deposited and then pulled back out again as if it were still saved. `Goal.savedThisMonth` (§3.8) is unaffected by this change and remains the gross, single-goal figure — this correction is specific to the Dashboard's account-wide aggregate, which is the one place gross-vs-net actually misleads a user browsing multiple goals at once. Also excludes any goal that's since been marked `COMPLETED`, or that's still `isUpcoming` (startDate hasn't arrived), on both sides (deposits and withdrawals) — the same two exclusions `monthlyTarget` already applies, otherwise a transfer into a now-finished or not-yet-started goal still counted as "this month's savings" against a target that never counted that goal at all. `sumTransferToGoalByCalendarMonth` filters via a subquery against `Goal.status`/`Goal.startDate` (`Transaction.toGoalId` is a plain FK, not a JPA relation, so it can't join directly); `sumWithdrawalsByCalendarMonth` filters via `TransactionGoalAllocation.goal.status`/`.goal.startDate`, a real `@ManyToOne` it can join on directly. See BR-25.

**`savingsMessage` logic (rounding corrected, v1.5.0; no-goals check corrected, v1.5.0):**
- If no goal currently counts toward `monthlyTarget` (none exist, or every one is `COMPLETED`/`isUpcoming`) → `"Set a savings goal to get started!"` — checked via an explicit `hasActiveGoals` flag rather than `monthlyTarget == 0`, since `0` can also be the legitimate result of an active goal that needs nothing more (e.g. its progress has already reached the target).
- Else, if `monthlyTarget − savedThisMonth < ₹1` → `"🎯 You are all set! Just hold on to it 💰"` — a sub-rupee remainder is rounding dust once real paise-level transactions are being netted in, not a meaningful amount to ask someone to go save; the old exact `savedThisMonth >= monthlyTarget` check missed this and could report "You can save ₹0 today!", which reads as nonsense rather than "you're basically done."
- Else, if `totalAvailableBalance < ₹1` (zero, under a rupee, or overdrawn) → `"Add money to your accounts to start saving towards your goal!"` — a floored balance of ₹0 or below would read as "every ₹0 counts".
- Else, if `totalAvailableBalance < remaining` → `"Save what you can — every ₹{totalAvailableBalance, floored} counts towards your goal! 💪"` (floored, since rounding *up* here would overstate money the user doesn't actually have).
- Else → `"You can save ₹{remaining, ceiling} today!"` — ceiling, not floor: flooring a fractional remainder (e.g. ₹5000.60) would tell the user ₹5000 is enough when it's actually ₹0.60 short of the real target.

---

### Analytics

#### GET /analytics/cashflow-summary
Powers the 4 summary cards on the Cash Flow screen.

**Query params:**
```
from=2026-07-01&to=2026-07-31   inclusive date range — both required
```

Both `from` and `to` are required (`400` if either is missing), and `from` must not be after `to` (`400` otherwise). There is no `mode` or `anchor` param — period shape (this week, this month, a custom range) is entirely the frontend's concern. The Angular period-navigator computes the boundaries for whatever it's displaying — today's month on first load, a shifted range on prev/next navigation, an arbitrary picked range — and always sends them explicitly; the backend never infers a period from a single date. See "Period filtering — `GET /transactions` and `GET /analytics/cashflow-summary`" at the start of §6 Transactions for why this replaced an earlier three-mode (`MONTHLY`/`WEEKLY`/`CUSTOM`) design that never reached the frontend.

**The response includes the resolved period** so Angular can display "July 2026" or "27 Jul – 2 Aug" without computing it client-side:

**The four cards and what drives them:**

| Card | Formula | Color coding |
|---|---|---|
| Income | SUM of `INCOME` transactions in period | neutral |
| Expense | SUM of `FIXED_EXPENSE` + `VARIABLE_EXPENSE` in period | neutral |
| Savings | SUM of `TRANSFER` to goal in period, net of the same period's allocation-ledger withdrawals, + savings rate % | > 20% green · 10-20% yellow · < 10% red |
| Debt Ratio | SUM of `REPAYMENT` / SUM of `INCOME` × 100 | < 30% green · 30-50% yellow · > 50% red |

**Savings rate** displayed inside the Savings card — not a separate card.

**Debt Ratio** covers all repayments — EMIs to banks and repayments to individuals alike.

**Savings — corrected to net out withdrawals (v1.5.0):** originally a pure gross figure (`SUM of TRANSFER to goal in period`), carrying the exact same known gap as Dashboard's `savedThisMonth` above — a BR-19 withdrawal or BR-20 balance correction in the same period was invisible to it, so pulling money back out of a goal still showed as full savings. Fixed the same way: `AnalyticsService.sumTransferToGoal` now subtracts `GoalAllocationService.sumWithdrawalsByDateRange` from the gross deposit sum before returning it, using the request's `from`/`to` directly. `savingsRate` (`savings ÷ income × 100`) is computed from this corrected, net `savings` figure, so a rate that previously could read well above 100% purely from an uncorrected gross number now reflects genuine savings performance.

**Special cases:**
- `INCOME = 0` → savings rate and debt ratio show `null` (not 0%)
- `REPAYMENT = 0` → debt ratio shows `0.0` (green)

```json
{
  "data": {
    "period": {
      "from": "2026-07-01",
      "to": "2026-07-31"
    },
    "income": 50000.00,
    "expense": 15919.19,
    "savings": 10000.00,
    "savingsRate": 20.0,
    "debtRatio": 0.0
  }
}
```

---

#### GET /analytics/monthly/{financialYear}/{month}
Full monthly breakdown. **Phase 2** — deferred until `MonthSummary` computation is built.

#### GET /analytics/yearly/{financialYear}
Full FY rollup. **Phase 2** — deferred. Year view in the Cash Flow screen is also Phase 2.

### Banks

#### GET /banks
The bank catalog a user picks from when adding a `BANK` account. Authenticated, standard envelope. Returns active banks only, ordered by `displayOrder` then `name`, each as `{ code, name, colorLight, colorDark }`: the bank's colour as `#RRGGBB` for text on a white page and on a `#121212` page (BR-36), so the app keeps no colour map for banks. There is no order field. It changes only in a migration, so the response carries `Cache-Control: private, max-age=86400` and an `ETag`; a request with a matching `If-None-Match` gets `304`.

```json
{
  "data": [
    { "code": "SBI", "name": "State Bank of India", "colorLight": "#2B7FD1", "colorDark": "#2B7FD1" },
    { "code": "HDFC", "name": "HDFC Bank", "colorLight": "#0B3A6F", "colorDark": "#1B7CE8" },
    { "code": "ICICI", "name": "ICICI Bank", "colorLight": "#F58220", "colorDark": "#F58220" }
  ]
}
```

---

### Categories

#### GET /categories
All active, user-selectable categories. Called once on app load, cached on the Angular side. Excludes `isInternal = true` rows entirely — the `Opening Balance` category (`cat-35`) never appears here, since it's system-reserved (BR-17) and would otherwise show up as a pickable option in the Add Entry category dropdown.

```json
{
  "data": [
    { "id": "cat-12", "name": "Groceries", "icon": "🛒", "isSystem": true },
    { "id": "cat-20", "name": "Paycheck", "icon": "💵", "isSystem": true }
  ]
}
```

---

### Profile

#### GET /profile
#### PUT /profile
```json
{
  "defaultCurrency": "INR",
  "financialYearStartMonth": 4,
  "motivationalQuotesEnabled": true
}
```

---

### LLM Insights

#### POST /insights/generate
```json
{
  "period": "MONTHLY",
  "financialYear": "FY24-25",
  "month": 3,
  "metrics": ["SAVINGS_RATE", "TOP_EXPENSE_CATEGORIES", "DEBT_INCOME_RATIO", "DAILY_SPEND_TREND"]
}
```

**Response 200:**
```json
{
  "data": {
    "insightId": "uuid",
    "generatedAt": "2024-06-14T09:41:00",
    "period": "MONTHLY",
    "summary": "Your savings rate this month is 20%, which is strong...",
    "insights": [
      {
        "metric": "SAVINGS_RATE",
        "value": 20.0,
        "assessment": "GOOD",
        "message": "You are saving 20% of your income, above the recommended 15–20% target.",
        "suggestion": "Consider increasing your Emergency Fund contribution by ₹2,000."
      }
    ]
  }
}
```

The service collects the `MonthSummary` data + goal progress + category breakdown, builds a structured prompt, calls the LLM API, and returns parsed insights. Raw prompt and response stored for history/debugging.

---

## 7. Computed Metrics Reference

| Metric | Formula | Used in |
|---|---|---|
| Balance percentage | `totalBalance / (totalIncomeThisMonth + openingBalanceThisMonth) × 100`, `null` if denominator is 0 | Dashboard ring |
| Saved this month *(v1.5.0)* | `SUM(TRANSFER.amount) - SUM(withdrawal allocations)`, current calendar month, excluding goals now `COMPLETED` — see BR-25 | Dashboard savings message |
| Daily expense limit | `balance / daysRemainingInMonth` | Monthly summary |
| Debt-income ratio | `totalDebt / totalIncome × 100` | Monthly summary |
| Savings rate | `totalSavings / totalIncome × 100` | Monthly summary |
| Planned monthly savings *(v1.5.0)* | `targetAmount / totalMonths` (startDate to endDate), ignores progress — see BR-21 | Goal card |
| Current monthly savings required *(v1.5.0)* | `max(0, (targetAmount - currentProgress + creditedThisMonth) / monthsRemaining - creditedThisMonth)`, baselined from today — see BR-21, BR-25 | Goal card |
| Behind schedule *(v1.5.0)* | `!isUpcoming && plannedMonthlySavings > 0 && currentMonthlySavingsRequired > plannedMonthlySavings` — see BR-25 | Goal card |
| Dashboard monthly target *(v1.5.0)* | `Σ (currentMonthlySavingsRequired + creditedThisMonth)` across non-`COMPLETED`, non-upcoming goals — reuses `GoalResponse`/`GoalCreditService`, not a separate formula — see BR-25 | Dashboard balance card |
| Goal progress % | `currentProgress / targetAmount × 100` | Goal progress bar |
| Free balance *(v1.5.0)* | `account.currentBalance - Σ(currentProgress of that account's active goals)` | Withdrawal allocation guard (BR-19) |
| Days until due | `nextDueDate - today` | Planned amounts list |
| Display due string | `≤ 30 days → "in X days"`, `> 30 days → "5 August"` | Planned amounts list |
| Financial year label | See BR-04 below | Transaction, summary |
| FY month (1-based April) | `date.month >= 4 ? date.month - 3 : date.month + 9` | Transaction, summary |

---

## 8. Seed Data

Applied by the baseline Flyway migration `V1__baseline.sql` on first launch. The bank catalog rows are separate: the repeatable `R__banks.sql` upserts them on every start.

```sql
INSERT INTO categories (id, name, icon, is_system, is_active, is_internal, display_order) VALUES
('cat-01','Account','📊',1,1,0,1),
('cat-02','Adjustment','🔄',1,1,0,2),
('cat-03','Allowances','💰',1,1,0,3),
('cat-04','Cashback','💸',1,1,0,4),
('cat-05','CC Payment','💳',1,1,0,5),
('cat-06','Clothing','👔',1,1,0,6),
('cat-07','Donation','🤝',1,1,0,7),
('cat-08','Family & Friends','👨‍👩‍👧',1,1,0,8),
('cat-09','Food & Beverages','🍔',1,1,0,9),
('cat-10','Fuel','⛽',1,1,0,10),
('cat-11','Gifts','🎁',1,1,0,11),
('cat-12','Groceries','🛒',1,1,0,12),
('cat-13','Grooming','💈',1,1,0,13),
('cat-14','Healthcare','🏥',1,1,0,14),
('cat-15','Household','🏠',1,1,0,15),
('cat-16','Insurance','🛡',1,1,0,16),
('cat-17','Investments','📈',1,1,0,17),
('cat-18','Loan','🏦',1,1,0,18),
('cat-19','Miscellaneous','📦',1,1,0,19),
('cat-20','Paycheck','💵',1,1,0,20),
('cat-21','Pets','🐾',1,1,0,21),
('cat-22','Phone','📱',1,1,0,22),
('cat-23','Refreshment','😋',1,1,0,23),
('cat-24','Refund','↩️',1,1,0,24),
('cat-25','Rent','🏠',1,1,0,25),
('cat-26','Restaurant','🍽',1,1,0,26),
('cat-27','Savings','🐷',1,1,0,27),
('cat-28','Subscriptions','🔔',1,1,0,28),
('cat-29','Telephone','☎️',1,1,0,29),
('cat-30','Tips','🤌',1,1,0,30),
('cat-31','Transport','🚌',1,1,0,31),
('cat-32','Utilities','💡',1,1,0,32),
('cat-33','Vehicle','🚗',1,1,0,33),
('cat-34','Wellness','🧘',1,1,0,34),
('cat-35','Opening Balance','🏛️',1,1,1,35);
```

`cat-35` is `isInternal = true` — set only by BR-01's auto-generated opening-balance `SETTLEMENT`, never user-selectable (BR-17). Every other row is `isInternal = false`, unchanged from the original 34-category set.

---

## 9. Key Business Rules

### BR-01: Opening Balance Auto-Transaction
When an account is **created** (`POST /accounts`) with `currentBalance > 0`, the service automatically creates a `SETTLEMENT` transaction, category `Opening Balance` (`cat-35`, `isInternal = true` — see BR-17), dated today, `notes = "Opening balance"`. This is what appears as "Current Balance / Opening Balance MAXIS Bank" in the Figma Cash Flow list. The user never creates this manually. Amount is always positive (enforced by `@DecimalMin(0)` on the request).

`Opening Balance` is a deliberately separate category from `Adjustment` (used by BR-02) even though both are system-generated `SETTLEMENT` rows — Dashboard's `balancePercentage` (§6, §7) sums this month's opening-balance transactions specifically by category to make the metric sensible on onboarding day, and a later BR-02 correction must never be counted the same way (see §6 Dashboard note).

### BR-02: Balance Correction Auto-Transaction
When an existing account's `currentBalance` is **edited** (`PUT /accounts/{id}` with a `currentBalance` differing from the stored value), the service automatically creates a second `SETTLEMENT` transaction for the delta, category `Adjustment` (`cat-02`, unchanged from BR-01's category), dated today, `notes = "Balance adjustment: ₹{old} → ₹{new}"` (both amounts normalized via `stripTrailingZeros().toPlainString()` so one side never shows a spurious decimal the other doesn't — e.g. `₹30500 → ₹32000`, not `₹30500.0 → ₹32000`). Unlike BR-01, this delta may be negative (a downward correction). Triggered by deliberate user action — editing the account, not the general-purpose Add Entry form — but the transaction itself is system-generated, not user-typed.

**Interaction with the goal allocation ledger (v1.5.0):** a downward correction on a goal-linked account is now checked against that account's total earmarked goal progress before it's accepted — see BR-20.

**Design rationale (BR-01 & BR-02):** Both mirror the **Adjustment Method** real banks use for reconciliation corrections — the original record is never edited; a new entry bridges the gap, with the discrepancy described in that new entry rather than silently merged into history. See §3.4.

### BR-03: Transfer Atomicity
A TRANSFER updates two balances simultaneously — source account debited, destination account/goal credited. This two-sided effect must succeed or fail together in all three operations:

- **POST /transactions (TRANSFER):** wrap creation and both balance updates in a single `@Transactional` block. If the destination credit fails, roll back the source debit entirely.
- **PUT /transactions/{id} (TRANSFER amount or account change):** load the old row first, reverse both the old debit and old credit, then apply both sides of the new amounts — all within a single `@Transactional` block. Partially reversing one side without the other silently creates or destroys money; this is the most serious possible bug in a finance app.
- **DELETE /transactions/{id} (TRANSFER):** reverse both sides atomically — restore the source balance and reverse the destination credit/goal contribution in one transaction.

Amounts involved in a TRANSFER are always net-zero for the user's total wealth (`totalIncome`/`totalExpense` analytics exclude TRANSFER-typed transactions for exactly this reason).

### BR-04: Financial Year Derivation
Server-side only. Never trust the client to set this. Computed once at creation from `date`, and **recomputed whenever `date` changes** — including a later `PUT /transactions/{id}` that corrects the date on an existing row. Without this recompute step, `financialYear`/`month`/`calendarMonth`/`calendarYear` could silently drift out of sync with `date`, the one failure mode that makes storing derived fields unsafe (see §3.6, "Two calendars").
```
If date.month >= 4:
  financialYear = "FY" + (year % 100) + "-" + ((year + 1) % 100)
  month         = date.month - 3            // April=1, May=2 ... Dec=9
Else:
  financialYear = "FY" + ((year - 1) % 100) + "-" + (year % 100)
  month         = date.month + 9            // Jan=10, Feb=11, Mar=12
```

### BR-05: Balance is the Source of Truth
`account.currentBalance` is updated with every transaction POST, PUT, and DELETE. It is never recalculated from the full transaction history.

**On PUT (amount correction):** load the old stored amount *before* overwriting the row — reverse the old amount's effect on `currentBalance`, then apply the new amount's effect. The old value must be captured before it's overwritten; this is an implementation-order constraint, not just a design one. For a TRANSFER, this reversal applies to both the source and destination account, not just the source — see BR-03.

**On DELETE:** reverse the stored amount's exact effect. Never re-derive the amount from anywhere — use what was actually stored on that row. For a TRANSFER, this again means both the source and destination account, not just the source.

**Destination account is always a stored snapshot, never re-derived.** `to_account_id` is populated for *every* TRANSFER, whether the user picked a destination account directly or picked a goal — in which case `to_account_id` is the account backing that goal at creation time, resolved once and stored. Same reasoning as the amount above: a goal's linked account could theoretically be reassigned later, and re-deriving the destination live via `to_goal_id → goal.account` at update/delete time would silently reverse the wrong account's balance if that ever happened. `to_goal_id` remains purely a progress-tracking tag (BR-07) — it never substitutes for `to_account_id` as the source of truth for *which balance moved*.

### BR-06: Month Summary Invalidation
Any create, update, or delete on a transaction sets `month_summaries.is_dirty = true` for the affected month(s). Summaries are recomputed lazily on next `GET /analytics/**` call for that month, or eagerly via a background recalculation.

**Cross-month edge case:** if a `PUT /transactions/{id}` changes `date` such that the transaction moves from one month/FY to another — e.g. correcting a June entry to May — **both** months must be invalidated: the old month (a transaction left it, its totals decreased) and the new month (a transaction arrived, its totals increased). Setting `is_dirty = true` on only one of the two months silently leaves the other month's cached summary permanently wrong.

### BR-07: Goal Progress Source
`goal.currentProgress` moves in both directions, symmetric with how `currentBalance` moves for a TRANSFER (BR-05):

- **Arriving:** a TRANSFER with `toGoalId` set increases the target goal's `currentProgress` by the amount.
- **Leaving:** a TRANSFER whose *source* account (`accountId`) is itself goal-linked (BR-12) decreases that goal's `currentProgress` by the amount — this is the withdrawal path, moving money back out of a goal account into a regular one. As of v1.5.0, *which* goal(s) and how much each contributes is explicit, via the allocation ledger — see BR-19 — rather than assumed to be the account's one and only goal.

No direct PUT endpoint for `currentProgress`. Deleting a transaction reverses whichever of the two effects above applied. Editing the amount reverses the old contribution and applies the new one (same reversal pattern as BR-05, applied to `currentProgress` instead of `currentBalance`) — implemented as part of `PUT /transactions/{id}`, not a separate goal-specific endpoint. A transaction can only trigger one side of this — never both — since `to_account_id` can't equal `account_id` (see BR-15).

### BR-08: Planned Amount Advancement
When a PlannedAmount's `nextDueDate` passes, or when a transaction is logged with `plannedAmountId` set, `nextDueDate` advances by the frequency interval. For `ONE_TIME` frequency, mark `isActive = false` after it triggers.

### BR-09: Onboarding Step Progression
- Step 0 → 1: when first account is created
- Step 1 → 2: when first planned amount is created (**Phase 2 — `plannedAmountsAdded` is hardcoded `false` in MVP**)
- Step 2 → 3: when first goal is created
- Steps only advance, never go backward
- Dashboard `onboardingChecklist` always reflects real data counts, not just the step number

### BR-10: Soft Delete
Accounts, goals, and planned amounts use soft delete (`is_active = false`). Transactions are never soft-deleted — deletion reverses side effects and removes the record — except `SETTLEMENT` rows, which cannot be deleted at all, see BR-11. Categories marked `is_system = true` cannot be deleted at all.

### BR-11: Settlement Transactions Are Fully Immutable
A `SETTLEMENT` row (BR-01's opening balance, BR-02's balance correction) cannot be edited or deleted at all, at the API layer — not just its `notes`. `PUT /transactions/{id}` and `DELETE /transactions/{id}` both reject a `SETTLEMENT` outright (`400`) before any other validation runs, with a plain message explaining these are system-generated and not directly editable or deletable.

**Why this had to be a hard, upfront block rather than a frontend-only restriction:** the Angular UI already disabled edit/delete controls on `SETTLEMENT` rows, but that only protects the one client that bothers to check — a direct API call bypasses it entirely. A `SETTLEMENT` represents a point-in-time fact about an account's balance as of a specific moment (BR-01's setup, or a specific BR-02 correction); silently editing or deleting one afterward would corrupt that historical record the same way altering a bank statement line after the fact would — exactly the reconciliation practice this rule protects (see §3.4).

Every other transaction type keeps its existing `PUT`/`DELETE` behavior — `amount`, `category`, `date`, and `notes` all remain editable, and deletion reverses balance/goal side effects normally. `type`, `accountId`, `toAccountId`, and `toGoalId` remain non-editable via `PUT` regardless of transaction type — see §3.6 Immutability.

### BR-12: Goal-Linked Accounts Are Protected From Direct Expense Transactions
An account linked to at least one active, non-completed goal (`isActive = true`, `status != 'COMPLETED'`) is a **protected account**. The following transaction types are blocked when `accountId` resolves to a protected account:

```
BLOCKED:  FIXED_EXPENSE, VARIABLE_EXPENSE, LENDING, BORROWING, REPAYMENT
ALLOWED:  INCOME, TRANSFER, SETTLEMENT
```

**Why blocked types are blocked:** These represent money leaving the account in ways that bypass the goal's intended purpose. Blocking them forces the user to make a conscious two-step decision — TRANSFER to a spending account first, then log the expense — keeping the withdrawal tracked and deliberate.

**Why allowed types are allowed:**
- `INCOME` — money arriving into the account is always fine. No salary designation concept exists in MnyAce; a user may receive income directly into their savings account.
- `TRANSFER` — this is the correct mechanism for moving money between accounts, including withdrawing from a goal account back to a spending account. Always tracked, always visible in history. As of v1.5.0, this is exactly the path that now records *which* goal(s) a withdrawal draws from — see BR-19.
- `SETTLEMENT` — system-generated (BR-01/BR-02), never user-initiated via Add Entry form.

**Implementation:** `TransactionService.createTransaction` checks whether the source `account` is goal-linked before accepting the transaction. Uses `GoalRepository.existsByAccountIdAndActiveTrueAndStatusNot(accountId, "COMPLETED")`.

**Not re-checked on `PUT /transactions/{id}`, deliberately:** `type` and `accountId` are both immutable via update (§3.6), so the exact combination this rule polices can never change after creation — there's no path where an edit could introduce a *new* violation, only ever re-flag a transaction that predates a goal being linked to its account, which would block a legitimate correction with no protective benefit.

**No account type constraint:** Any account type (`CASH`, `BANK`, `WALLET`) may back a goal. The protection comes from the goal linkage, not the account type. FDs and RDs are out of scope for MVP — see §11.

### BR-13: Transaction Backdating Warning
When a transaction's `date` is more than 7 days before the `account.createdAt` date (the account setup date), the API returns an optional `warning` field alongside the normal success response. The transaction is NOT blocked — the user may legitimately be reconstructing history from a bank statement. The warning informs them that their opening balance may need updating to reflect the historical transaction.

Applies identically on `POST /transactions` and on `PUT /transactions/{id}` whenever the request changes `date` to a backdated value — editing a transaction into a backdated date deserves the same nudge as creating one that way. An update that doesn't touch `date` never evaluates this check, no matter how far in the past the transaction already sits.

**Why 7 days:** Minor date differences (timezone, bank processing delay) should not trigger warnings. Significant backdating (more than a week before setup) is the meaningful case.

**Frontend responsibility:** Show the warning as a toast notification once per account per session. Suppress subsequent warnings for the same account to avoid repetitive friction during bulk historical entry.

### BR-14: Authentication Requires an Existing Principal
A cryptographically valid JWT can still reference a `userId` that no longer exists (e.g. after a database reset, or an account deletion feature added later). `JwtAuthFilter` verifies the referenced user still exists (`UserRepository.existsById`) before marking a request as authenticated — a token for a deleted user is treated identically to an invalid one, and the request falls through unauthenticated to the standard `401 UNAUTHORIZED` response via `JwtAuthEntryPoint`. This must be uniform across every endpoint; no controller or service should independently decide what a stale-but-valid token means.

### BR-15: Transfer Destination Cannot Equal Source
`POST /transactions` rejects a TRANSFER whose resolved destination account is the same account as the source — `400 Bad Request`. This check runs against the *resolved* account, so it catches both ways a user could trigger it: picking the same account directly as `toAccountId`, or picking a goal (`toGoalId`) whose backing account happens to be the same account they're transferring from.

**Why this matters beyond being a meaningless entry:** a self-transfer's balance effect nets to zero on `currentBalance` regardless (the same account gets debited and credited by the same amount), but if the destination was reached via a goal, `currentProgress` still increases by the full amount under BR-07's "arriving" rule — with no real money having moved anywhere. That's phantom savings: the goal shows progress a bank statement would never confirm. Rejecting the self-transfer at creation is simpler and safer than trying to special-case the goal-progress math around it.

### BR-16: Transaction Date Cannot Be in the Future
Both `POST /transactions` and `PUT /transactions/{id}` reject a `date` later than today — `400 Bad Request`. Unlike BR-13's backdating warning, this is a hard block, not a soft warning, because the two directions aren't symmetric: backdating has a legitimate real-world justification (reconstructing history from a bank statement), so it's allowed with a nudge; a future-dated transaction has no equivalent justification, because `date` means "when the money actually moved" (§3.6) and money that hasn't moved yet cannot have a transaction date.

**Why this matters beyond being conceptually odd:** every transaction's balance effect applies immediately and unconditionally on `POST` (BR-05 — `currentBalance` is updated in real time). A future-dated expense would debit `currentBalance` *today*, silently understating the money the user actually has available right now — corrupting the single most load-bearing number in the app, along with everything computed from it (`balancePercentage`, BR-12's goal-protection check, the Dashboard total). This isn't a UI inconvenience to work around with better month-navigation; it's a data-integrity gap that had to be closed at the source.

**Where genuinely-future information belongs instead:** a known upcoming payment or expected income has a real home already — `PlannedAmount` (Phase 2, deferred, see §11) — not `Transaction`. The distinction is deliberate: a `Transaction` is a ledger fact (money definitely moved), while a `PlannedAmount` (and any forecast built on top of it) is a prediction (money is expected to move). Letting a future date into `Transaction` would blur a boundary real accounting always keeps separate — a general ledger never contains forecast rows.

### BR-17: Internal Categories Are System-Reserved
A category with `isInternal = true` (currently just `Opening Balance`, `cat-35`) exists purely for the app's own bookkeeping and must never be user-visible or user-selectable:

- **`GET /categories`** excludes every `isInternal = true` row from its response entirely — it never reaches the Angular category dropdown in the first place.
- **`POST /transactions` and `PUT /transactions/{id}`** reject a request naming an internal category's ID — but *identically* to how they reject a nonexistent one (`404 Category not found`), not with a distinct `400` explaining why. This is deliberate, not an oversight: a distinguishable error would let a caller enumerate which category IDs are reserved just by probing responses, the same enumeration risk `/auth/signin`'s intentionally-generic `401` (§6 Auth) is designed to prevent. Implementation is a single `.filter(c -> !c.isInternal())` folded into the existing `findById(...).orElseThrow(...)` category lookup — no separate branch to leak through.

**Why this exists:** without it, a client could tag an ordinary expense with `Opening Balance`'s category ID, which would silently count that expense as opening-balance inflow in Dashboard's `balancePercentage` calculation (§6) — corrupting a metric that's supposed to reflect real onboarding funding, not an arbitrary transaction a user (or a bug) happened to mislabel.

### BR-18: Invite-Based Onboarding & OTP Security
Replaces open self-registration entirely (`POST /auth/signup` removed, v1.4.0). A new `User` is created in exactly two ways: `AdminBootstrapRunner` seeds the first `ADMIN` from env vars at startup, using `ADMIN_FIRST_NAME` and `ADMIN_LAST_NAME` for the name that invite emails show as the inviter, "Admin User" if they are blank (solving the chicken-and-egg problem of nobody existing yet to send the first invite), and every subsequent `User` is `MEMBER`, created only through this flow.

**The three-step state machine:** `PENDING` (admin created the invite, email sent) → `AWAITING_OTP` (invited person submitted name/password, code sent) → `COMPLETED` (code verified, `User` created; every other invite for the same email is deleted at that moment, together with any staged password hash; if several invites for one email complete at the same moment, exactly one account is created and the rest get the same 404, or the retryable 503 if the database is busy). The `User` row does not exist until the final step — `pendingFirstName`/`pendingLastName`/`pendingPasswordHash` hold the staged details in the interim, cleared the instant they're promoted to a real `User`.

**An email is one identity regardless of case.** Emails are trimmed and stored lowercase (`EmailNormalizer`, `Locale.ROOT` so the result never depends on the server's locale), and every lookup — signin, bootstrap, the invite check — ignores case, so `Alice@x.com` and `alice@x.com` can never be two accounts. Creating an invite for an email that already has a user returns `409`; an expired or unfinished invite does not count, because the `User` row only exists once the OTP is verified, so an admin can always re-invite.

**OTP is treated exactly like a password, not like a lesser secret:** the 6-digit code is BCrypt-hashed with the same `PasswordEncoder` bean before storage (`otpCodeHash`) — never stored or logged in plaintext. Expires after 10 minutes. Capped at 10 guesses per invite for its whole lifetime: a resend issues a fresh code but does not reset the count, otherwise resending every 60 seconds would hand an attacker a fresh set of guesses indefinitely. Each guess is spent with a single atomic `UPDATE … WHERE otp_attempts < max` *before* the code is compared, so a burst of parallel requests cannot all pass a read-then-write check and exceed the cap. Once the cap is spent the invite is dead and an admin issues a new one.

**Resend cooldown without a schema change:** rather than adding a dedicated "last sent" column, the 60-second cooldown is derived from the `Invite` entity's existing `updatedAt` (auto-maintained by `@LastModifiedDate`) — one fewer migration, one fewer thing that can drift out of sync with reality.

**The user cap is enforced at verification, not at invite creation:** `POST /api/admin/invites` only warns if `app.max-users` is already reached — it doesn't block, since an admin may legitimately want to queue invites while deciding who to remove. The real gate is in `verifyOtp`: `userRepository.countByRole("MEMBER") >= maxUsers` is checked immediately before creating the `User`, deliberately ahead of the OTP-match check itself, so a workspace that's full rejects cleanly regardless of whether the code is correct — and so a correct code is never wasted against `MAX_OTP_ATTEMPTS` for a reason unrelated to the code being wrong. First-to-verify wins over first-to-click-the-link if two invited people race past the cap.

**Why `/auth/invites/{token}/**` sits under `/auth/**` rather than its own permitted path:** every step of this flow happens before the invited person has a JWT, so it must ride the same `permitAll` rule `/auth/signin` already uses — no separate Spring Security exemption to maintain in parallel.

**Why `GET /auth/invites/{token}` is safe to leave unauthenticated, unlike `verify-otp`:** a 6-digit OTP has only a million possible values, which is exactly why it's capped at 10 guesses (above) and why its POST steps are IP rate-limited (BR-27) — but the invite token itself is 32 random bytes, effectively unguessable within any practical timeframe. Knowing the token is already equivalent to having received the invite email; the lookup adds no new way to find or confirm a token, it only reveals the email tied to one you already hold. It still shares the invite IP bucket (BR-27), as a request-volume backstop for an open endpoint.

### BR-19: Account Balance Must Always Cover Earmarked Goal Progress *(added v1.5.0)*
The single invariant this rule protects, across every transaction type, both create and edit, and delete: **`account.currentBalance ≥ Σ(currentProgress of that account's active, non-completed goals)`, always, after any operation completes.** This governs any operation whose balance effect could push an account below its own earmarked total — a TRANSFER drawing down a goal-linked source account (whether the destination is a plain account or itself a goal, via `toGoalId`), an `INCOME` being reduced on edit, or an expense-type (`FIXED_EXPENSE`/`VARIABLE_EXPENSE`/`LENDING`/`BORROWING`/`REPAYMENT`) amount being increased on edit. `SETTLEMENT` never reaches this check — it's blocked from editing and deleting entirely (BR-11). *Which* goal(s) a transaction drew from, and how much from each, is recorded via `transaction_goal_allocations` (§3.6a) rather than assumed to be a single goal per account — an account can back more than one active goal at once.

**Free balance** is the amount of a goal-linked account's balance not currently earmarked for any goal: `currentBalance − Σ(currentProgress of that account's active, non-completed goals)`. An operation within free balance needs no goal allocation at all.

**Two ceilings, not one — the shared guard behind every call site below:** a requested resulting balance is checked against two thresholds, in order:
1. **Hard ceiling — the balance would go below ₹0:** the money doesn't exist at all, full stop. No allocation choice changes that, so this is a plain `400` with no `code` and no mention of goals — reallocation talk is actively misleading when reallocating isn't the fix.
2. **Soft ceiling — the balance would stay ≥ ₹0 but drop below the earmarked total:** the money exists but is claimed by a goal. Reallocating goal money genuinely can close the gap, so this is the only case that gets `ApiErrorCodes.GOAL_ALLOCATION_SHORTFALL` with the structured `details` payload (`freeBalance`, `shortfall`, `availableGoals` — see §6).

An account with no active goals never reaches the soft ceiling — `freeBalance == currentBalance` whenever `Σ(goal progress) = 0`, so any shortfall there is a hard-ceiling shortfall by definition.

**On create, and on a TRANSFER funding a goal via `toGoalId`:** the *source* account's own invariant is always checked, regardless of what the destination is. Crediting a goal via `toGoalId` credits that goal's own backing account too — it's a deposit and a goal credit at once — but that's purely a destination-side fact and says nothing about whether the *source* account can still afford what it's giving up. An optional `goalAllocations: [{goalId, amount}]` is supplied when the amount exceeds the source's free balance; if omitted and free balance alone is insufficient, `400` with the structured payload above, naming the source account's own available goal(s).

**On update, when the relevant amount changes**, the existing allocation is reconciled in four tiers, tried in order — the same shape for TRANSFER and for a non-TRANSFER balance impact, with one difference at tier 2:
1. **Explicit wins.** A `goalAllocations` in the request always replaces whatever was recorded before, in full — never merged.
2. **Reuse if still valid.** For TRANSFER, the prior allocation is kept as-is if it still satisfies both account-level guards against the new amount, even where the new amount is larger (the extra funded from free balance). For a non-TRANSFER edit, reuse is narrower — only when the prior allocation's total still exactly matches the shortfall recomputed for today's amount. This narrower check matters in practice: a frontend that always sends `amount` in the payload, unchanged, must not re-trigger tier 4 on an edit to an unrelated field (category, date, notes) just because `amount` is present — tier 2 is keyed off whether the allocation still closes *today's* gap, never off whether `amount` appears in the request body.
3. **Drop if no longer needed.** If the new amount, on its own, fits entirely within free balance, the prior allocation is released to empty and the response carries an `info` message — not `warning` — explaining that the goal money is no longer needed. This is good news (money freeing up), not a caution.
4. **Ask, never guess.** If neither of the above holds, the request is rejected using the two-ceiling check above — a plain message if the hard ceiling is hit, or `ApiErrorCodes.GOAL_ALLOCATION_SHORTFALL` if reallocating goal money could still close the gap.

**The dividing line between tiers 3 and 4 is deliberate:** tier 3 only fires when the operation needs *zero* goal help at the new amount — nothing left to decide. Tier 4 fires whenever *any* goal help is still needed but the system can't determine which goal(s) should provide it — resolved by asking, never guessing. The system never redistributes or reinterprets a user's earmarked goal money without either an explicit instruction or the allocation becoming provably unnecessary.

**Per-goal bounds, independent of the account-level guards above:** a DECREASE (withdrawal) cannot exceed a goal's own `currentProgress`; an INCREASE cannot push `currentProgress` past `targetAmount`. These fire even when the account-level totals would otherwise allow the request.

**On delete — same invariant, with an explicit-confirmation escape hatch instead of an ask tier.** There's no request body on `DELETE` to supply a fix in, so an unconfirmed shortfall is a hard refusal (`400`, `DELETE_REQUIRES_CONFIRMATION`, same structured `details` as the soft ceiling above) rather than an ask — there's nothing to pick, since the goal(s) that would go under-covered are already fixed by the transaction's own allocations, not an open choice. An optional `confirm` query param (default `false`) lets the caller proceed anyway: `DELETE /transactions/{id}?confirm=true` bypasses *only* the soft-ceiling refusal, never the hard ceiling — going below ₹0 isn't a goal-bookkeeping tradeoff to consent to, it's an impossible transaction, so `confirm` has no effect on it at all. A confirmed delete that left a real shortfall returns an `info` message (not `warning` — the caller already knew and chose this; it's reporting a consequence already agreed to, not raising a new caution) naming the account and the amount left uncovered. `confirm=true` is a no-op whenever nothing was actually short — identical response to an unconfirmed delete, no `info` field.

The balance effect and the goal-allocation reversal are both applied in memory, fully, *before* the invariant is checked (confirmed or not) — never checked against the stale, not-yet-reversed state. This ordering is what makes the check honest: `account`/`goal` entities are managed JPA entities inside the same `@Transactional` method, so if the check fails after the in-memory reversal has already run, Spring rolls back the whole transaction (nothing was flushed yet) — the same guarantee an exception thrown partway through a `prisma.$transaction` callback gives, discarding every write made through it. Checking against the pre-reversal state instead undercounts what deleting the transaction would actually do, by exactly the amount of any goal allocation attached to it. For a TRANSFER, both the source and destination account are checked independently — a destination account can itself be goal-linked, and un-crediting it on delete can push it below its own earmarked total regardless of what happens on the source side.

**A confirmed delete can leave a lasting, accepted shortfall.** Once a goal-linked account has been knowingly left under-covered this way, that gap doesn't heal itself — any *later* delete touching the same account will keep surfacing the same shortfall (correctly: the invariant still doesn't hold), not a new one. Paying it down requires an explicit corrective action — adding funds, reducing the goal's target, or marking it complete — the same recovery path the refusal message itself points to.

**Allocation-item guards (apply to every `goalAllocations` payload, this rule and BR-20 alike):** each `amount` must be strictly positive, cascaded via `@Valid` on every request DTO into `GoalAllocationItem`'s own constraint. A single list also can't name the same `goalId` twice, checked at the application layer ahead of the table's own `UNIQUE (transaction_id, goal_id)` constraint — this check lives once in `GoalAllocationService.applyAllocations`, the shared method behind both this rule and BR-20.

**Deliberately not addressed by this rule (see §11):** crediting a goal via `INCOME` directly, reallocating between two goals without a real transaction causing it, and editing an existing transaction's goal split without also changing the amount that drives it.

### BR-20: Balance-Correction Goal Allocation *(added v1.5.0)*
The second trigger point of the same regression BR-19 addresses: a downward `PUT /accounts/{id}` correction (BR-02) on a goal-linked account is checked against that account's total earmarked goal progress before it's accepted, reusing BR-19's structured shortfall payload and per-goal guard.

**Trigger:** `earmarked = Σ(currentProgress of the account's active goals)`. If the corrected `currentBalance` is still `≥ earmarked`, the correction only reduces free balance — nothing goal-related happens, same as before this rule existed. Only a balance dropping *below* `earmarked` needs a goal to give something up, since the account no longer physically holds enough to back everyone's earmarked amount.

**Single-shot, not tiered — deliberately simpler than BR-19:** a balance correction is always a brand-new `SETTLEMENT/Adjustment` event (BR-02) each time, never an edit to a prior correction, so there is no existing allocation to reconcile against. Only a validate-or-commit check is needed, not BR-19's four-tier reconciliation.

- No `goalAllocations` supplied, and the new balance is short → `400` with the same `InsufficientFreeBalanceDetails` shape BR-19 uses (`freeBalance`, `shortfall`, `availableGoals`) — `shortfall` here is `earmarked − newBalance`, not the transfer-amount-minus-free-balance formula BR-19 uses, but the same response shape lets a single frontend picker component handle both triggers.
- `goalAllocations` supplied → guard is `sum(allocations) == shortfall`, exactly — unlike BR-19's withdrawal guard, which only caps allocations at the transaction amount (`≤`), this rule requires an exact match, both ways. **Corrected post-ship:** the guard originally allowed `≥ shortfall`, reasoning that covering more than strictly required was a harmless deliberate choice. Testing surfaced that this let a client silently deflate goal progress beyond what the balance change actually required — e.g. a ₹1,000 shortfall "covered" by ₹1,000 from *each* of two goals, turning a ₹1,000 correction into an unexplained ₹2,000 loss of earmarked money. Both under- and over-allocation are now rejected. Each individual amount is still bounded by that goal's own `currentProgress`, via the same per-goal DECREASE guard `GoalAllocationService.applyAllocations` already enforces — this fires independently of the aggregate check, so a goal with only ₹5,000 earmarked can't supply ₹8,000 toward the shortfall even when the combined total across goals would otherwise cover it.
- If `goalAllocations` is supplied but isn't actually needed — the corrected balance still covers `earmarked`, or the balance didn't change at all — the correction still succeeds and returns an `info` message (not `warning` — nothing cautionary happened, the selection was simply unnecessary) instead of silently discarding the unused selection.
- The resulting allocation rows attach to the `SETTLEMENT/Adjustment` transaction this correction creates — visible in that transaction's `goalAllocations` breakdown exactly like a withdrawal TRANSFER's own allocation rows.

This closes the second half of the originally reported regression: a manual balance correction on a goal-linked account no longer leaves its linked goals' progress silently stale.


### BR-21: Goal Target & Timeline Editing Guards *(added v1.5.0)*
Four independent guards on `POST /goals` and `PUT /goals/{id}`, closing gaps where the original target/date editing logic had no validation at all.

**`accountId` is locked once `currentProgress` is non-zero.** Moving a goal to a different account while it already holds progress would let the goal claim money the new account never actually funded — the same integrity concern BR-19 protects on the transaction side. `PUT /goals/{id}` rejects an `accountId` change (`400`, naming the current progress) unless `currentProgress` is exactly `0`; the destination account must also be active.

**`startDate` is immutable.** It isn't accepted on `UpdateGoalRequest` at all — not validated-and-rejected, simply not a field the client can send. `startDate` anchors `plannedMonthlySavings`'s frozen baseline (below), so letting it move would let a user retroactively lower their own historical pace.

**`endDate` can move in either direction**, extend or shorten, on both create and update. Two checks apply independently: it must be today or later (`400`, a distinct message from the gap check below), and it must still clear a 1-month gap from `startDate`. `startDate` itself is also validated as today-or-later, but only on create — not re-checked on update, since it's immutable and was already validated when the goal was created.

**`targetAmount` cannot drop below `currentProgress`** on update — lowering the target below what's already saved would put the goal in an impossible negative-remaining state.

**Calendar-month convention, used everywhere above and in both savings-pace fields below:** month gaps and remaining-month counts are computed by stripping the day-of-month off both dates before diffing (`date.withDayOfMonth(1)`), not by exact elapsed-day arithmetic. Oct 6 2026 → Nov 5 2027 reads as 13 months this way (12 calendar-month boundaries crossed from Oct to the following Nov), matching how a loan tenure or EMI schedule is read in practice, rather than 12 (one day short of a full exact-day cycle) under strict `ChronoUnit.MONTHS.between`. Accepted trade-off: a 1-day gap crossing a month boundary (e.g. Oct 31 → Nov 1) now also reads as "1 month" for the minimum-gap check — no separate day-based guard layered on top for that edge case.

**`plannedMonthlySavings` vs. `currentMonthlySavingsRequired` — two distinct fields, replacing the original single `monthlySavingsRequired`:**
- `plannedMonthlySavings` (serialized from the stored `monthlySavingsRequired` column) is the frozen plan: `targetAmount / totalMonths` (`startDate` to `endDate`), computed ignoring `currentProgress` entirely. Set at creation; re-baselined — recomputed from the same formula against the new values — only when `targetAmount` or `endDate` change via `PUT`. A deposit or withdrawal alone never touches it.
- `currentMonthlySavingsRequired` (computed at read time, never stored) is the live figure: `(targetAmount - currentProgress) / monthsRemaining`, baselined from *today*, recomputed on every read.

The two start out equal on a freshly created goal and diverge the moment any progress is made or time passes — `plannedMonthlySavings` answers "what did I commit to," `currentMonthlySavingsRequired` answers "what do I need to do from here." Earlier in development both were accidentally the same progress-subtracting formula under different baseline dates, making "planned" silently drift with every deposit instead of staying a fixed reference — corrected before shipping.

### BR-22: Goal Completion Lifecycle *(added v1.5.0)*
`status` has existed on the entity since MVP, but nothing in the codebase ever set it to `COMPLETED` — every check that branched on it (BR-12's account-protection release, BR-19's "non-completed goals" earmark total, blocking a TRANSFER into a completed goal) was dead code, reachable only by a direct database edit. Two explicit endpoints close the gap:

**`POST /goals/{id}/complete`** sets `status = COMPLETED`, but only once `currentProgress >= targetAmount` — `400` otherwise, naming the amount still remaining. This confirms the goal was *reached*, not a way to close it out early; lowering `targetAmount` first (BR-21, bounded at `currentProgress`) is the explicit path for someone who wants to mark a goal done before hitting the original number. Rejects if already `COMPLETED`.

**`POST /goals/{id}/reopen`** reverts `status` back to `IN_PROGRESS` — for undoing an accidental complete. `400` if the goal isn't currently `COMPLETED`.

**A `COMPLETED` goal is locked from `PUT /goals/{id}` edits entirely** (`400`, checked before any other update validation) — editing target or dates on a goal that's already done has no meaningful effect and would be confusing to allow.

**No `PAUSED` status, deliberately.** Considered and explicitly shelved — no concrete use case identified yet for a goal being paused rather than simply left `IN_PROGRESS` with no deposits. `PAUSED`/`UPCOMING` remain in the DB `CHECK` constraint (unused headroom from the original migration) but the application never sets either. See §11.

### BR-23: Goal Progress Never Exceeds Target on Credit *(added v1.5.0)*
A TRANSFER arriving into a goal via `toGoalId` already clamped its credit to the destination account's free balance (BR-19), but not to the goal's own remaining headroom — a transfer larger than what's left to reach `targetAmount` could push `currentProgress` past `targetAmount`, undermining BR-19's own earmark invariant from the other direction.

**Fix:** the credit applied to the goal is now `min(transferAmount, freeBalance, remainingHeadroom)`, where `remainingHeadroom = targetAmount - currentProgress` (floored at `0`). The clamp is non-blocking, matching the existing free-balance clamp's shape — the TRANSFER itself still moves the full `transactionAmount` between the two accounts; only how much of it is credited toward the goal is capped. The difference is tracked via `transaction.goalCreditApplied`, which can therefore be less than `transaction.amount`.

**`goalCreditApplied` is now actually serialized (gap closed same v1.5.0).** The field above was computed and persisted on the entity from the moment BR-23 shipped, but `TransactionResponse` never mapped it — a client had no way to tell a fully-credited cross-account transfer apart from a headroom-capped one, since both looked identical in the API response (same `amount`, nothing else to compare). `goalCreditApplied` is now a field on `TransactionResponse` itself (nullable; only meaningful for a TRANSFER with `toGoalId`), so this is finally checkable without inspecting the database directly.

**A capped credit also surfaces a one-time `info` message**, the same `info` field §6's response envelope already carries for BR-19/BR-20's allocation-release notices — e.g. *"'Laptop Fund' only needed ₹1000 more to reach its target — the remaining ₹2000 was added to Bank of India's balance instead."* Set in `applyGoalProgress` whenever `goalCreditApplied < amount`, and returned on both `POST /transactions` and `PUT /transactions/{id}` (merged with `PUT`'s own BR-19 allocation-release info, which takes priority on the rare overlap where both fire on the same edit). Like every other `info`/`warning`, it's a one-time notice on the mutating response itself — re-fetching the transaction later via `GET /transactions` shows `goalCreditApplied` (it's persisted) but not the message (it isn't).


### BR-24: Goal List Filtering & Ongoing/Upcoming Ordering *(added v1.5.0)*
`GET /goals?status=...` only accepts `IN_PROGRESS` or `COMPLETED` (case-insensitive, normalized to uppercase before matching against the stored column) — any other value is rejected with `400` rather than silently matching nothing, which is what the unguarded query previously did on a bad or mistyped value.

Within the `IN_PROGRESS` result, goals are grouped ongoing (`startDate` has already arrived) before upcoming (`startDate` is still in the future) — `displayOrder` only breaks ties within each group, it doesn't decide placement between the two groups. A goal whose `startDate` hasn't arrived yet is not a distinct persisted status: `status` still reads `IN_PROGRESS` for it, same as any other non-completed goal (§3.8 notes `UPCOMING` itself is unused DB headroom, BR-22). Instead, each `GoalResponse` carries a computed `isUpcoming` boolean (`startDate.isAfter(today)`), recalculated fresh on every read rather than stored or flipped by a background process — the goal simply reads as ongoing the moment `startDate` arrives, no migration or scheduled job involved. This mirrors the same computed-vs-stored split BR-21 draws between `currentMonthlySavingsRequired` and `plannedMonthlySavings`.

---


### BR-25: Monthly Savings Netting, Behind-Schedule Signal & App-Wide Clock *(added v1.5.0)*

**`currentMonthlySavingsRequired` nets out this month's own credit.** The average pace needed from here doesn't by itself know whether this month's installment has already landed — a goal that's already deposited enough this month shouldn't still show the full average-pace figure as outstanding. `creditedThisMonth` (deposits minus withdrawals, scoped to this goal and the current calendar month — deposits sum `transaction.goalCreditApplied`, not `transaction.amount`, to respect BR-23's overflow clamp; withdrawals sum `TransactionGoalAllocation.amount`) is added back before the pace is computed, then subtracted once: `averagePaceNeeded = (targetAmount - currentProgress + creditedThisMonth) / monthsRemaining`, `currentMonthlySavingsRequired = max(0, averagePaceNeeded - creditedThisMonth)`. Adding it back first is what stops this month's own payment from being counted twice — once implicitly via `currentProgress` (which already includes it), once explicitly via the subtraction.

This isn't a one-time correction baked into a single read — `monthsRemaining` keeps shrinking every month regardless of whether a deposit was made, while `remainingAmount` only drops when a deposit actually lands. So a missed month needs no explicit "missed month" tracking: the average-pace figure for the following month rises on its own, because the same remaining amount is now divided by one fewer month. The system doesn't forgive a skipped month by design.

**`creditedThisMonth` is computed once, in `GoalCreditService` (`goal/`), and reused everywhere this number is needed** — by `GoalService` when building each `GoalResponse`, and by `DashboardService` when assembling `monthlyTarget` (§6 Dashboard). Dashboard's `monthlyTarget` is `Σ (currentMonthlySavingsRequired + creditedThisMonth)` across non-`COMPLETED`, non-upcoming goals (the pace before netting, so `savedThisMonth` is subtracted once, in `savingsMessage`), built by running each goal through the same `GoalResponse.from(goal, creditedThisMonth)` the Goals screen uses rather than a separately maintained formula — the two screens read the same computed value and can't drift apart.

**The same `COMPLETED`- and `isUpcoming`-goal exclusions extend to `savedThisMonth`.** `monthlyTarget` and `savedThisMonth` are meant to be read against each other (`savingsMessage` is literally `monthlyTarget - savedThisMonth`), so if one excludes a goal and the other doesn't, the comparison stops meaning anything. `TransactionRepository.sumTransferToGoalByCalendarMonth` and `TransactionGoalAllocationRepository.sumByUserIdAndCalendarMonth` (§6 Dashboard, `savedThisMonth`) now exclude both `COMPLETED` goals and goals still `isUpcoming`, the same two exclusions `monthlyTarget`'s goal loop already applied — a deposit into a goal that's since been marked done, or into one that hasn't started yet (`TransactionService` allows pre-funding an upcoming goal; it only blocks deposits to a `COMPLETED` one), no longer inflates `savedThisMonth` against a `monthlyTarget` that never counted that goal at all.

**`savingsMessage`'s "no goals" branch now checks an explicit flag, not `monthlyTarget == 0`.** The same reasoning as `isBehindSchedule` below: since `monthlyTarget` can legitimately be `0` for a reason other than "no goals exist" (an active goal that needs nothing more), inferring "no goals" from that value stopped being safe. `DashboardService` now passes an explicit `hasActiveGoals` boolean — whether any non-`COMPLETED`, non-upcoming goal exists — computed from the same goal list `monthlyTarget` itself is built from.

**`isBehindSchedule`** = `!isUpcoming && plannedMonthlySavings > 0 && currentMonthlySavingsRequired > plannedMonthlySavings` — true once the live pace needed has risen past the original frozen plan, i.e. real time (or a target/date edit) has outpaced what was committed to at creation. A freshly created or not-yet-started goal can never read `true`: on creation `plannedMonthlySavings` and `currentMonthlySavingsRequired` are computed from the same inputs and start out numerically equal, and `isUpcoming` separately guards the not-yet-started case. Computed server-side rather than left to the frontend, specifically so a future server-side notification/scan can read it without the client having already fetched the goal.

**`AppClock`** (`shared/util/AppClock`, pinned to `Asia/Kolkata`) replaces every ad hoc `LocalDate.now()` across the app (goal, transaction, dashboard, and analytics modules) as the single source of "today." MnyAce is a single-user, India-only app, so the correct behaviour is "today in India," not "today on whatever timezone the server's host or JVM happens to be running in" — a server deployed on a UTC host would otherwise compute goal month-boundaries, `isUpcoming`, and `isBehindSchedule` up to a day off from the user's own calendar. Mirrors the existing `FinancialYearUtil` utility-class pattern (private constructor, static methods, same package).

### BR-26: Refresh Token Rotation, Reuse Detection & Multi-Device Sessions

A `RefreshToken` is opaque (32 random bytes, URL-safe base64) and never a JWT — a JWT's self-describing nature is the wrong shape for something whose entire job is revocability. Only its SHA-256 hash is ever stored (`tokenHash`); the raw value is returned once, in the sign-in/refresh response body, and never persisted anywhere server-side.

**Every sign-in starts a new `familyId`, and every device gets its own.** One `RefreshToken` row exists per login/device, all sharing the same `userId` but each login starting a distinct `familyId` — this is what lets reuse-detection revoke *one* compromised device chain without touching a user's other active sessions elsewhere.

**Rotation is one-shot and chained, not reusable:** every `POST /auth/refresh` call revokes the presented token and issues a brand-new one in the same `familyId` (`RefreshTokenRevoker.rotateValid`). The old token's `revokedAt` is set the instant the new one is issued — there is never a window where both the old and new tokens are simultaneously valid.

**Reuse detection is the actual security mechanism, not an afterthought:** presenting a token that's already been revoked (`RefreshTokenRevoker.checkAndHandleReuse`) is treated as a signal that the token was stolen and used by someone else after the legitimate client already rotated past it — the *only* other way a revoked token could resurface. The response is to revoke every other token still active in that same `familyId`, killing the whole chain, not just the one token presented — an attacker and the legitimate client racing to use the same stolen token both end up locked out, forcing a fresh sign-in.

**Duplicate and concurrent refreshes are not treated as theft.** A client that fires `/auth/refresh` twice at once (a tab resuming, two parallel requests hitting an expired JWT) presents the same token twice. Rotations of one token are serialized in-process (a striped lock keyed on the token hash — MnyAce is a single instance, and SQLite fails rather than waits when two transactions try to upgrade a read to a write). The first rotation wins; a token that was rotated within the last 5 seconds is refused with the same generic `401` but its family is left intact, so the winner's new token keeps working. Presenting a rotated token *after* that window is treated as reuse and revokes the family as described above. If the database is still busy with another writer, the request answers `503` with `Retry-After`, never `500`.

**A session also has an absolute lifetime.** Sliding expiry alone would let a stolen token on a lost or dormant device stay alive forever, because only the thief ever refreshes it, so nothing clashes and reuse detection never fires. Every token therefore carries `sessionStartedAt`, the time of the original password sign-in, copied unchanged into each rotated token. A token's `expiresAt` is the earlier of 30 days from issue and `sessionStartedAt` + `refresh-token.max-session-days` (90), and rotation additionally refuses any session older than the cap, so lowering the setting applies to sessions that are already running. Past the cap the response is the same generic `401`, and the user signs in with their password again. `DELETE /sessions` ends every session of the caller at once, which is the remedy for a lost device, and a password change does the same while the device that made the change gets a fresh session.

**Revoked tokens are kept for reuse detection, a few per session.** Reuse detection depends on being able to tell "this token never existed" apart from "this token existed but was already used", so a token revoked by rotation stays as a row. Each rotation prunes the session's revoked rows down to the newest `refresh-token.keep-revoked-per-session` (3), so the table holds a handful of rows per session rather than one per refresh. The trade-off: a token replayed after more than that many rotations reads as unknown (the same generic `401`) instead of triggering family revocation. Signing out (logout, sign out of one device or everywhere, a password change or reset) deletes the session's rows outright: with the whole family gone there is nothing left to replay, and a replayed token gets the same generic `401`. A daily job (`RefreshTokenCleanupJob`, 03:30 IST, `refresh-token.cleanup.*`) deletes rows that expired more than 7 days ago; an expired token cannot be used anyway, so removing it loses nothing. The job runs inside the app (single instance, idempotent delete, catches up on the next run if one is missed).

**Why the revoke-then-throw design needed its own transaction boundary, not just its own method:** the naive version — one `@Transactional` method that revokes on reuse-detection and then throws — silently lost the revoke, because Spring's default behaviour rolls back an entire method's writes when it throws an unchecked exception, including writes that happened earlier in the same method. The fix is structural, not cosmetic: `checkAndHandleReuse` (the revoke) and the method that eventually throws (`RefreshTokenService.rotate`) must live far enough apart — a genuinely separate bean (`RefreshTokenRevoker`), called by a method (`rotate`) that carries no `@Transactional` of its own anywhere in its *own* call chain — that the revoke's transaction can commit independently before anything downstream throws. The same reasoning is why `AuthService.refresh()` deliberately carries no `@Transactional`: annotating it would silently fold `RefreshTokenRevoker`'s "independent" transaction back into `refresh()`'s own, since Spring's default propagation joins an already-open transaction rather than starting a new one — reintroducing the exact bug the separate bean was built to avoid, just one call-frame higher.

**`RefreshTokenIssuer.issue()` always resolves the `User` association before returning it**, via `Hibernate.initialize(user)`, rather than relying on something downstream to touch a getter. A lazy `@ManyToOne` proxy only resolves when a field getter is actually called on it — merely passing the reference through a method or a record never triggers that — so without this, `AuthService.refresh()` reading `rotated.user().getEmail()` after `RefreshTokenRevoker`'s transaction had already closed would throw `LazyInitializationException`.

**`/auth/logout` deletes by `familyId`** — `RefreshTokenService.revokeFamilyOf`, not a bulk SQL statement. An `@Modifying` JPQL bulk update proved unreliable against this app's SQLite + HikariCP + Hibernate combination in practice — it would report rows affected without the write durably persisting — so every path that ends a session (rotation's cascade, logout, sign out of one device or everywhere, a password change or reset) fetches the affected rows as managed entities and saves or deletes them individually, the same write path every other entity in this app already relies on.

**Lifetimes:** the JWT (`token`) is short-lived (`jwt.expiration-ms`, currently 15 minutes) and names its session in a signed `sid` claim (the refresh-token family). On every request the API checks that the session still has a live refresh token, so logout, sign out everywhere, a password change and reuse detection end an access token at once, not after 15 minutes; a token without a `sid` is rejected. The `RefreshToken` is long-lived (`refresh-token.expiration-days`, currently 30 days, counted from when each token is issued — every rotation issues a fresh one, so a session ends after 30 days without a refresh) and *is* individually revocable, which is the entire point of separating the two: a stolen JWT expires within minutes and dies at once when its session is revoked; a stolen `RefreshToken` is the one that actually needs active revocation. In prod, `ProdSecretsGuard` refuses to start if `jwt.secret` is the public dev default or shorter than 32 bytes, so a missing `JWT_SECRET` can never silently leave tokens signed with a key that is published in the repo.

**On the web/PWA target, the `RefreshToken` never touches JavaScript-reachable storage.** A native client has no equivalent to a browser's JS-reachable storage, so the raw token in the response body was always fine there — but a PWA with no secure native keychain would otherwise have to hold a 30-day bearer credential somewhere `localStorage`/`sessionStorage`-adjacent, which is also exactly where a successful XSS payload can read it. MnyAce treats that as an unacceptable trade for a token whose entire blast radius, by design, is "full account access for 30 days." The fix is to never let the raw value reach app JS at all on web: the server sets it directly as an `HttpOnly; Secure; SameSite=Strict; Path=/auth` cookie, and the browser attaches it automatically on same-origin requests to `/auth/refresh` and `/auth/logout` without the client ever reading or storing it.

**The split is driven by one request header, not a second code path per platform.** `AuthController`/`InviteSignupController` read `X-Client-Platform` and branch purely on whether it equals `"web"` (via the shared `RefreshTokenCookieWriter` component); absent or any other value (`"ios"`, `"android"`, omitted entirely) falls through to today's unchanged body-based behaviour, so native requires zero changes and zero awareness of the cookie path. All of this branching — reading the header, resolving incoming-token-from-cookie-vs-body, building/clearing the `Set-Cookie` header — lives exclusively in the controller layer. `AuthService`, `InviteService`, `RefreshTokenService`, `RefreshTokenRevoker`, and `RefreshTokenIssuer` take and return a plain raw token string exactly as before and have no idea a cookie exists; the entire feature is a transport-layer concern layered on top of an unchanged rotation/reuse-detection core.

**No CSRF token scheme is needed, but credentialed CORS is.** The web app (`https://app.mnyace.com`) and the API (`API_DOMAIN`) are different origins, so the browser only sends the cookie on cross-origin calls when the client uses `credentials: 'include'` and the API answers with `Access-Control-Allow-Credentials: true` against an explicit origin — `CorsConfig` sets `allowCredentials(true)` with an allow-list that never contains `*`. `SameSite=Strict` is what stands in for a CSRF token: the two hosts must share a registrable domain (they are same-*site* though cross-*origin*), so the cookie rides along for the app's own calls and is withheld from any request initiated by another site, including a form POST or `<img>`/`fetch` from a malicious page. If the API were ever moved to a different registrable domain the browser would treat the cookie as third-party and withhold it, breaking web refresh. The custom `X-Client-Platform` header additionally forces a CORS preflight, which an origin outside the allow-list cannot pass. The residual exposure is any other subdomain of the shared domain: it is same-site too, so no untrusted content should ever be hosted on a sibling subdomain. `CorsConfig` also lists `X-Client-Platform` in `allowedHeaders`. The header match is exact and case-sensitive: `WEB` is treated as native and receives the token in the body. `CorsConfig` also exposes `Retry-After` and `X-Request-Id` (`exposedHeaders`); without that a browser hides both from the web client's JavaScript, so it could not honour a `429` or `503` wait or quote a request id to support.

### BR-27: Rate Limiting on `/auth/*` and `/api/**`

Both endpoints are `permitAll` by necessity — there's no JWT yet to gate them — which makes them the two places an attacker can throw unlimited requests at the app without ever authenticating. `/auth/signin` is the one place a password can be guessed at all; `/auth/refresh` does real work (a DB lookup, a full rotation) on every call regardless of whether the presented token turns out to be valid, making it a cheap target for request-volume abuse even without a valid token.

**Implementation is Bucket4j (token-bucket), not a fixed window**, deliberately: a fixed window ("N per minute") resets to zero in a single lump at the clock boundary, while a token bucket refills continuously and proportionally throughout the window. This means a real user who mistypes a password, pauses, and retries a minute later never feels throttled, while a genuine brute-force attempt — requests fired back-to-back with no gap for the bucket to refill — still gets capped hard. Confirmed empirically: a human-paced manual test let more attempts through than the configured capacity (tokens regenerating between attempts), while a scripted back-to-back curl loop hit the exact configured limit before being rejected.

**`/auth/signin` carries two independent buckets, not one, because they defend against two different attack shapes.** A per-IP bucket (`rate-limit.signin.ip.*`, default 5 per 60s) catches one source hammering many accounts. A per-email bucket (`rate-limit.signin.email.*`, default 10 per 900s) catches the opposite and more realistic credential-stuffing shape: one target account being guessed at from many different IPs, which an IP-only limit would completely miss. The email is read out of the request body before the rate-limit check and normalized (trimmed, lowercased) so casing variations can't be used to dodge the bucket. `/auth/refresh` and `/auth/logout` share one per-IP bucket (`rate-limit.refresh.ip.*`, default 20 per 60s) — a stolen or guessed refresh token is already caught by reuse-detection (BR-26), so this exists purely as a request-volume backstop, not an authentication defense.

**Buckets are held in memory (Caffeine), not Redis**, which is the correct tradeoff specifically because MnyAce runs as a single Lightsail instance — a distributed store would be pure overhead with nothing to coordinate across. Caffeine's `expireAfterAccess` evicts idle keys automatically, which matters because a plain `Map` would let an attacker grow the bucket structure forever just by varying the IP or email on every request; a bounded, self-cleaning cache closes that off. The one real cost of in-memory state: every counter resets on a container restart/redeploy — a non-issue for this threat model, since a redeploy clearing an attacker's counter isn't a meaningful win for them.

**`/auth/invites/{token}/{signup|verify-otp|resend-otp}` share one per-IP bucket** (`rate-limit.invite.ip.*`, default 10 per 60s). `verify-otp` is a guessable six-digit code; the per-invite guess cap in BR-18 is the real defense, and this bucket keeps a single source from hammering many invites or flooding the mailer. The read-only `GET /auth/invites/{token}` shares the same bucket, since an open endpoint should not be free to hammer; the token is unguessable, so this is a volume backstop only.

**Password recovery adds four buckets**, all per IP or per email and held in memory like the rest. `/auth/forgot-password` has a per-IP bucket (`rate-limit.forgot-password.ip.*`, default 5 per 900s) and a daily per-IP bucket (`rate-limit.forgot-password.ip-daily.*`, default 10 per 86400s), reasons `forgot_password_ip` and `forgot_password_ip_daily`. `/auth/reset-password` has a per-IP bucket (`rate-limit.reset-password.ip.*`, default 10 per 900s) and a per-email bucket (`rate-limit.reset-password.email.*`, default 10 per 900s), reasons `reset_password_ip` and `reset_password_email`; its body is read (4 KB cap) for the normalized email, as for sign-in. The per-email and daily mail caps for `forgot-password` are counted from the database rather than held in memory, so a restart cannot reset them — see BR-29.

**`GET /api/health` has its own per-IP bucket** (`rate-limit.health.ip.*`, default 120 per 60s), reason `health_ip`, and does not count toward the shared `/api/**` bucket below. Clients poll it while showing the "updating" notice, so a separate bucket keeps that from using up the budget real calls share. Over the limit the answer is `429 TOO_MANY_REQUESTS` with `Retry-After`.

**Every `/api/**` request shares one per-IP bucket** (`rate-limit.api.ip.*`, default 300 per 60s) as a flood guard. The filter runs before the JWT check, so unauthenticated floods count too, and `OPTIONS` preflights do not. Over the limit the response is `429 TOO_MANY_REQUESTS` with `Retry-After`, and a `rate_limited` event with reason `api_ip` is logged. The limit is per IP, so many users behind one carrier or office address share it.

**Password changes have their own per-user bucket** (`rate-limit.password-change.user.*`, default 5 per 900s), consumed by the service after the request shape is validated and before the current password is checked. It is keyed on the user, not the IP, because the caller is already authenticated.

**The client's real IP is read from `X-Forwarded-For`, trusted directly rather than resolved via Tomcat's `RemoteIpValve` or Spring's forwarded-headers machinery**, because the `api` service in `docker-compose.yml` is `expose`d on the Docker network only, never `ports`-published to the host — Caddy is the *only* thing that can ever reach the container directly, so that header can only ever have been set by Caddy itself, never forged by an external caller bypassing it. CI enforces this: the build fails if `docker-compose.yml` ever gives the `api` service a `ports:` entry. Adopting a CDN or other proxy in front of Caddy changes this model and requires configuring Caddy's `trusted_proxies` and restricting the origin to that proxy's address ranges. The IP is the first `X-Forwarded-For` entry; IPv6 addresses are keyed on their `/64` prefix (one subscriber normally owns a whole `/64`, so keying on the full address would give an attacker billions of fresh buckets), and IPv4-mapped IPv6 addresses collapse to plain IPv4.

**Enforcement is a `Filter` (`RateLimitFilter`), not a controller-level check**, registered via `.addFilterBefore(rateLimitFilter, JwtAuthFilter.class)` in both `DevSecurityConfig` and `ProdSecurityConfig` — it runs ahead of JWT parsing entirely, so a throttled request never reaches authentication or service-layer work at all. The filter decides whether a request is in scope from `getServletPath()` — the decoded, normalized path — never the raw request URI. Tomcat and Spring decode the path before routing, so matching the raw string would let `/auth/%73ignin` skip the limiter while still reaching the real endpoint. Reading the email for the per-email bucket requires peeking at the request body before the controller does, which a servlet request's single-read body stream doesn't normally allow; `CachedBodyHttpServletRequest` buffers the body once so both the filter and the downstream `@RequestBody` binding can read it. Because this runs before authentication, the IP bucket is charged *first* and the buffered body is capped at 4 KB: a larger body (declared or chunked) is refused with `413 PAYLOAD_TOO_LARGE` without being read into memory, so one anonymous request cannot exhaust the heap. A `429` response follows the same hand-written JSON envelope pattern as `JwtAuthEntryPoint`'s `401` (written directly to the response, since `GlobalExceptionHandler`'s `@RestControllerAdvice` only catches exceptions from controller-method execution, which a filter runs ahead of) and carries a `Retry-After` header in seconds, computed from Bucket4j's own refill estimate rather than a hardcoded value.

### BR-28: Security Event Logging

Security-relevant actions leave an audit trail separate from ordinary application logs, so "was this account attacked yesterday?" can be answered from a log, not from memory.

**One JSON line per event, using Elastic Common Schema field names**, so dashboards and alert rules in common log tools read it without translation: `@timestamp` (UTC), `event.category` / `event.action` / `event.outcome` (`success` or `failure`) / `event.reason`, `user.id`, `source.ip`, `user_agent.original` (capped at 200 characters), `http.request.id`, `service.name`, `service.environment`, and a small `labels` object for related ids. The events live in one catalogue (`SecurityEvent`): sign-in success and failure (`reason` `unknown_user` or `wrong_password`), `signout_all`, `signout_session` (with the session family), `rate_limited` (`reason` is the bucket that tripped: `signin_ip`, `signin_email`, `refresh_ip`, `invite_ip`, `api_ip`, `password_change_user`), `refresh_token_reuse` (with the session family), `password_change` success and failure, `password_reset_request` (existing accounts only), `password_reset` success and failure (`reason` `unknown_user`, `no_open_code`, `expired`, `attempts_exhausted`, `wrong_code` or `already_used`; never the code), `otp_lockout` (reason `password_reset_max_attempts` for a reset code), `invite_create` and `account_delete` (the id of the deleted user stays in the log line, which is why the log outlives the account, see BR-31). The `rate_limited` reasons also include `account_delete_user`, `forgot_password_ip`, `forgot_password_ip_daily`, `reset_password_ip`, `reset_password_email`, `forgot_password_email_daily`, `mail_budget_daily` and `health_ip`.

**What is never logged:** passwords, access or refresh tokens, OTP codes, invite tokens, and email addresses. People are identified by `user.id` only, a random UUID that is not derived from anything personal and is not a credential: knowing it grants no access, because every request is authorized from the access token and per-record ownership is enforced. The id and the IP address are still personal data (pseudonymous), so the log is treated as such: short retention and restricted access.

**Correlation without trust.** `RequestIdFilter` gives every request a server-generated id, put in the events and returned as `X-Request-Id`. A client-supplied id is ignored, so a caller cannot forge or collide ids. Every client-controlled value in an event (the user agent, for instance) goes through the JSON encoder, so it cannot inject extra lines, and logging never throws into the request it describes.

**Where events go.** Each event is written to the console and to `logs/security.log` (`security-log.file`; `/app/logs/security.log` in the container, on the `mnyace-logs` volume), rolled at 10 MB or daily, 7 days and 100 MB at most, so the file cannot fill the disk. Docker's own container logs are capped the same way (10 MB × 3 per service). The file is what an off-box shipper reads, because logs kept only on the server disappear with the server and can be altered by whoever compromises it.

**Shipping.** A `log-shipper` container (Fluent Bit, version pinned in `docker-compose.yml`) reads `security.log` read-only and forwards each line over HTTPS to Axiom (dataset `mnyace-security`, 30 days of retention on its free plan). It remembers how far it has read, so a restart neither resends nor skips lines, and it keeps retrying while Axiom is unreachable, while the local file keeps the events in the meantime. The application never talks to Axiom, so an outage there cannot slow a request, and only the shipper holds the ingest token. The shipper container has no published ports, a read-only filesystem, no extra capabilities and a 64 MB memory cap, and CI validates its config with `--dry-run` before any deploy. It needs three secrets: `AXIOM_HOST` (the edge domain shown for the account), `AXIOM_DATASET` and `AXIOM_TOKEN` (ingest-only).

### BR-29: Password Reset by Emailed Code

A user who has forgotten their password gets a 6-digit one-time code by email, then sets a new password with it. There is no link: the code is typed in, never put in a URL. It follows the invite OTP (BR-18), with the differences below.

**The code.** 6 digits from `SecureRandom`, valid 15 minutes, single use. Only an HMAC-SHA256 of `userId:code` is stored, keyed from the server's JWT secret rather than hashed with BCrypt: a 6-digit code can be brute-forced from any unkeyed hash, so the server-side key is what protects a leaked database, and BCrypt's slowness would also make requests for existing accounts measurably slower than for unknown ones. Rotating the JWT secret only voids codes that are 15 minutes old at most.

**Guesses.** At most 5 per code, and the guess is spent before the code is compared, so parallel requests cannot get extra tries. A wrong, exhausted, expired, already used or unknown-email code all answer one `400 INVALID_OR_EXPIRED_CODE` with one message. A request that fails password validation (weak, over-long, mismatched) is rejected before any guess is spent, so a typo in the password never burns the code. A new request replaces the user's earlier open code.

**No account enumeration.** `/auth/forgot-password` answers `200` with one message whether or not the email exists, and the email is sent from a small bounded background executor, so the response does not wait on the mail server. A repeat request inside the 60-second cooldown (`password-reset.request-cooldown-seconds`) or past the per-email daily cap is answered `200` with no mail, never an error that would show the account exists.

**The mail quota.** The mail provider allows 300 emails a day across invites, sign-up codes and resets. Resets are held to a budget of 60 a day across all users (`password-reset.mail.daily-budget`) and 3 a day per email (`password-reset.mail.per-email-daily`), counted per IST day from the rows in `password_resets`, so the counts survive restarts. Unknown emails create no row and cost nothing. When the day's budget is used up, every request gets `429 TOO_MANY_REQUESTS` with `Retry-After` set to the seconds until midnight IST; the answer is the same for every email, so it reveals nothing about any account. Past the per-email cap the answer stays `200`, as above. A person who knows real emails could use up the budget and block recovery until midnight; they cannot touch the quota reserved for invites. Raising `daily-budget` is the knob if real usage needs it.

**On success.** The new password is stored with the usual BCrypt, every refresh token of the user is revoked (all devices, and access tokens issued on those sessions stop working at once), and the code is marked used, all in one transaction. The response carries no tokens: the user is not signed in.

**Cleanup.** `PasswordResetCleanupJob` runs daily at 03:45 IST and deletes rows older than `password-reset.cleanup.retention-days` (default 2). It must stay at 2 or more, since the daily budget is counted from these rows.

**Out of scope.** Admin-initiated resets and non-email delivery.

---

### BR-30: Session Limit

**At most `session.max-per-user` (2) sessions are active per user; a newer one is restricted, never refused.** A correct password always signs in, so the person is never locked out and the server never has to describe a user's devices to someone who is not signed in. A session is one `familyId`. The user's live sessions (not revoked, not expired) are ordered by `sessionStartedAt`, then by `familyId`; the first 2 are active and any later one is restricted. The sign-in response carries `sessionRestricted`, and `/auth/refresh` re-evaluates it.

**A restricted session can only manage sessions.** `SessionGate` computes the state on every request in `JwtAuthFilter`, the same lookup that already checks the session is live, so enforcement is server-side and does not depend on the client. A restricted session may call `GET /api/sessions`, `DELETE /api/sessions/{id}` and `DELETE /api/sessions`, plus the public `/auth/refresh` and `/auth/logout`; every other authenticated endpoint answers `403 SESSION_LIMIT_REACHED` ("Too many active sessions. Sign out of another device to continue."). Because the state is derived rather than stored, signing out an older session lifts the restriction at once and an expired older session does the same, with no promotion step to get out of sync.

**At most one session waits.** A new sign-in first deletes any session already beyond the limit, so a user holds at most 3 live sessions: 2 active and 1 restricted. Sign-ins of one user queue behind a per-user lock (the app is a single instance) and the session is committed before the next one counts, so simultaneous sign-ins all succeed instead of failing on SQLite's single writer.

**Sessions are not bound to an IP address or a device.** Two browsers on the same phone are two sessions, and a session continues when its IP changes: mobile and Wi-Fi networks change address constantly, and binding to one would sign people out for no security gain. `ipAddress` (truncated to its network, so the stored value is no longer a full address) and `userAgent` are stored when the session starts and shown in `GET /api/sessions` so a user can tell similar devices apart; they are never compared against later requests.

**`lastActiveAt` tracks use, not just refreshes.** `JwtAuthFilter` records the time of each authenticated request on the session's live token (`SessionActivity`), for active and restricted sessions alike, and at most once per `session.last-active-throttle-seconds` (60) so a busy client costs one write a minute, not one per call. The write is a single-row update by token id; if SQLite is busy the write is skipped and the request carries on, so a missed heartbeat never fails a call. Sign-in and every rotation start the new token at the current time, so the value is also correct for a session that has not called the API since. `GET /api/sessions` sorts by it.

**Signing out deletes the session's rows** (BR-26). The sign-out events (`SIGNOUT_SESSION`, `SIGNOUT_ALL`) are audit-logged as before.

**Known limits.** Anyone with the password can sign in, list the sessions and sign one out, as with any password-only account. A new-device email and a second factor are the usual next controls and are not built.

---

### BR-31: Consent Record & Account Deletion

**Consent is recorded at sign-up.** `POST /auth/invites/{token}/signup` may carry `consentVersion` (which Privacy Policy and Terms the person accepted) and `adultConfirmed` (they are 18 or over). The server stamps them with its own time and stages them on the invite; `verify-otp` copies all three values onto the `User` (`consentVersion`, `consentAcceptedAt`, `adultConfirmed`) and clears them from the invite. They are optional until the frontend's consent checkbox is live, then become required; accounts created before that hold `null`. A client sending `adultConfirmed: false` is refused.

**Account deletion is a hard delete.** `DELETE /api/users/me` (password required) removes, in one transaction: the goal allocations of the user's transactions, their transactions, goals and accounts, every refresh token (so every session ends), password reset rows, and every invite row held under their email (matched case-insensitively), then the `User` row. Nothing is anonymised or kept. There is no month or year summary table to clear, because those figures are computed on read. The foreign keys do not cascade (only an allocation's link to its transaction does), so `AccountDeletionService` clears each table in foreign-key order and writes each step out before the next. The large tables (allocations, transactions, goals, accounts) go with one bulk statement each rather than row by row: measured on a local run, 50,000 transactions delete in about 0.3 s and 100,000 in about 0.6 s, against 4 s and 12 s row by row, and the single SQLite writer is held for that much less time. `AccountDeletionTest` seeds one of every kind of data, deletes, then scans every table for a `user_id`, `invited_by`, `email` or `transaction_id` that still points at the user, so a table added later that is not cleared fails the test.

**An admin cannot delete themselves here** (`409`): invites reference the admin who sent them, so deleting one would orphan or erase other people's invites. Removing an admin is a manual step.

**What deletion does not reach.** Backups (Litestream copies in the Backblaze bucket) and the security event log (Axiom) are separate stores that age out on their own retention; a deleted user's id and IP can remain in log lines until then. The privacy policy has to say so, with the periods.



### BR-32: Seeded Cash Account

**Every user has exactly one Cash account**, enforced by a unique partial index on `accounts(user_id)` where `type = 'CASH'`. Cash is not something users create: `POST /accounts` refuses `type: CASH`, and the name `Cash` is taken. The account is created with the user: at `verify-otp` for invited members (the user, their Cash account and the invite's completion commit in one transaction, so a failure leaves the invite open for a retry of the same code), at startup for the bootstrapped admin and test member. It is named `Cash`, has type `CASH`, and opens at ₹0 with no opening-balance entry.

**Cash cannot be overdrawn.** An income, expense, transfer, edit or delete that would take the Cash balance below ₹0 returns `400` (`This would take your Cash balance below ₹0, by ₹X. Update your cash balance first.`). A bank or wallet account may go negative, since an overdraft is real; a transfer larger than its source balance is refused for every type, as before. The guard refuses only an entry that makes a negative balance worse, so correcting an already negative Cash balance is never blocked.

**The user sets what they hold.** The balance is edited through `PUT /accounts/{id}` like any account, so a change records a `SETTLEMENT/Adjustment` (BR-02) and the usual goal-earmark guard applies. The account's name and colour can be edited. Its type can't change, no other account can become `CASH`, and it can't be deleted.

**Goals need a non-negative account.** A goal can't be created on, or moved to, an account whose balance is below ₹0 (`400`, `This account's balance is below ₹0. Bring it to ₹0 or more before linking a goal.`), so goal savings always sit in real money and the goal-protected balance never starts overdrawn.

**Everything else treats it as an ordinary account.** It counts in the accounts total and the dashboard balance, takes income, expense and transfers, and can back a goal (BR-12).

### BR-33: Account and Card Digits

**Why:** the Android app turns a bank SMS into a transaction, and the SMS names the account by its last 3 or 4 digits (`A/c XX3388`) and a card spend by its last 4 (`Card x8155`). The app matches those digits against the user's accounts, so the account stores them. Only these endings are ever stored, never a full account or card number.

**Shape.** `accountSuffix` is 3 or 4 digits; each `cardSuffixes` entry is exactly 4 digits, with no repeats and at most 5 per account. Only a `BANK` account may have either: `WALLET` and `CASH` return `400`. On the Cash account, a `null` or empty value counts as unchanged, since the edit form resends every field.

**Unique per user among active accounts**, because a match must be unambiguous. A card ending may not appear on two accounts, and an account suffix may not equal, or be the tail of, another account's suffix (`388` and `3388` could not be told apart in an SMS). Each breach returns `400 VALIDATION_ERROR` naming the field and never echoing the digits. A deleted account keeps its digits so it can be restored, but they are free to reuse while it is deleted: restoring re-checks them (`409 DIGITS_IN_USE`, see `POST /accounts/{id}/restore`). Adding an account at the same bank with digits that match a deleted account's (equal, or one the tail of the other) is `409 DELETED_ACCOUNT_EXISTS` with `details.accountId` of the deleted account, so the app can offer to restore it instead; it is checked after the active-account rules and creates nothing. The same digits at a different bank are not a match. The database backs this with a unique index on `(user_id, account_suffix)` over active accounts only, a `CHECK` on length and digits, and a `CHECK` that only `BANK` rows carry any.

**Required on a new `BANK` account.** `POST /accounts` with type `BANK` and a missing, `null` or blank `accountSuffix` returns `400 VALIDATION_ERROR` (`accountSuffix is required for a BANK account`), because without the digits an SMS cannot be matched to the account. `WALLET` is unaffected, and `cardSuffixes` stays optional. A client built before this rule creates `BANK` accounts without digits and gets this `400`.

**Editing.** On `PUT /accounts/{id}`, an omitted field is left alone, `cardSuffixes` replaces the list, and `accountSuffix` can be replaced but not removed: an explicit `null` on a `BANK` account is `400`, so an account that predates the rule keeps working (balance, colour) until the user adds its digits. The rules run before any field is changed, so a refused edit changes nothing, including the balance. The digits are not sensitive beyond the account name, but they are kept out of logs.

### BR-34: Import Reference and Source

**Why:** the Android app turns bank SMS into transactions and may read the same SMS more than once (a re-scan, a reinstall). Nothing else in the API is idempotent, so `POST /transactions` takes an optional `importRef`.

**`importRef` is unique per user.** It is a key the client makes up: the bank's reference number when the SMS carries one, otherwise a hash of the date, amount, card digits, merchant and the time the SMS arrived, so two genuine identical purchases differ while re-reading one SMS does not. A transaction that repeats a ref returns `409 DUPLICATE_IMPORT` with the existing transaction's id in `details`, and changes no balance and no goal. The check runs before anything is applied; a unique index backs it, so two simultaneous requests cannot both succeed (the loser answers `409` without the id). Blank counts as absent. Users are independent: the same ref is fine for two users. Deleting a transaction frees its ref, so the same SMS can be imported again afterwards.

**`source` records how a transaction was created**, `MANUAL` (typed in, the default) or `SMS`. It is set at creation and not editable, is returned on every transaction, and exists so the app can mark imports and analytics can split them out. Balance adjustments the API creates itself are `MANUAL`.

**`merchant` and merchant memory (extends the above).** An SMS import can send `merchant`, the counterparty the parser found. It is stored as given (trimmed) beside a normalised `merchantKey`, written once at creation; it is not returned, not editable, and not used for anything else. `notes` is deliberately not used, since the user can rewrite it at import time and later.

**The normalisation rule, applied on write and expected from the app when it looks a merchant up:**
1. Trim, then upper-case (locale-independent).
2. Collapse each run of whitespace to one space.
3. Remove every digit `0-9` and every one of these characters: `*` `#` `-` `_` `/` `.` `@`.
4. Collapse whitespace runs again and trim.
5. If nothing is left, there is no key: the row is stored but never learned from.

So `Swiggy `, `SWIGGY 1234` and `swiggy*` all become `SWIGGY`, and `AMZN*Mktp 12/34 - IN` becomes `AMZNMKTP IN`. Other punctuation and non-ASCII letters stay.

**What `GET /transactions/merchant-categories` returns.** The user's transactions that have a key, grouped by key. Per merchant the winning category is the one with the most transactions; a tie goes to the category touched most recently (`updatedAt`). It is read live from each transaction's current category, with no separate log, so a `PUT` that corrects a category changes what is learned and a deleted transaction stops counting. Inactive and internal categories (BR-17) are skipped: a merchant whose best category is inactive falls back to its next best, and is omitted when none is left. Merchants are ordered by most recent use, then capped by `limit`.

### BR-35: Bank Catalog and an Account's Bank

**Why:** the app shows an account as its bank plus the last digits (`BOI-2864`) and colours it by bank, so the account records which bank it is, picked from a list the server owns instead of free text that every client spells differently.

**The catalog** is the `banks` table, seeded by migration with the major Indian banks, ordered by how common they are. It is changed by editing the repeatable `R__banks.sql` (a new bank is a new row, retiring one sets its `is_active` to `0`), never by an endpoint. A bank made inactive disappears from `GET /banks` and cannot be picked again, but stays on the accounts that already use it, and an unchanged resend of its code on such an account is accepted. Codes are 2 to 10 upper-case letters or digits (`^[A-Z0-9]{2,10}$`); a lowercase code is `400`, not corrected.

**Two ways to set a `BANK` account's bank**, on `POST` and `PUT /accounts`:
- **Listed bank:** send `bankCode` alone. It must be in the catalog and active (`400` otherwise). The server sets `name` from the catalog and ignores any `name` sent. Because that name is shared, two accounts at the same listed bank are allowed (the digits tell them apart).
- **Other bank:** send `customBank: true` with `bankCode` and `name`, both required. The code follows the same pattern and must not exist in the catalog, active or not (`400`, `That bankCode is reserved by the bank list`). The name stays unique per user (`409`), like any account name outside the catalog.

`customBank` is stored and returned so a code that joins the catalog later is never mistaken for a listed bank: an existing custom account keeps its own name, and resending its own code on an edit is accepted. A `BANK` account may still have no `bankCode` (every account created before the catalog); it is never required, and such an account is edited as before.

**Only `BANK`.** `WALLET` and `CASH` return `400` for a `bankCode`, or for `customBank: true`; a `null` or `false` counts as unchanged, since the edit form resends every field. An account that moves from a listed bank to an "other" bank gets `409` if another account holds the name it is given.

**Editing.** On `PUT`, omitting `bankCode` leaves the bank and the name alone. A different `bankCode` switches the bank: another listed bank renames the account to its catalog name; moving between a listed and an "other" bank follows the two cases above (`customBank: true` and a `name` to go to "other", a listed `bankCode` alone to go back). Sending `customBank` without a `bankCode` that agrees with the stored value is `400`. Once the user has entered any transaction on the account, as source or as transfer destination, its bank is fixed (the system's own `SETTLEMENT` rows, such as the opening balance, do not count): a `PUT` that changes `bankCode` or `customBank` is `400 VALIDATION_ERROR` (`This account already has transactions, so its bank can't be changed; add a new account instead.`). Resending the current bank is fine, and so are `name` on a custom bank and `colorKey`. Goal allocations do not count. Everything is checked before any field is changed, so a refused edit changes nothing.

**`createdAt`.** Every account response carries `createdAt` as an ISO-8601 instant, the setup date BR-13 compares against, so the app can import a bank message for the account only if it is newer. It is never client-set, is ignored on `PUT`, and does not change when the account is edited.

**Where an account appears beside a transaction.** `bankCode` and `accountSuffix` sit beside the account name wherever it is embedded: the `account` and `toAccount` objects on every transaction response, and the `account` object on goal responses. The dashboard's `accounts` list is the full account object and carries them already, and its `lastEntries` are transaction responses. Together they let a cashflow row show `BOI-2864` without a second lookup.

### BR-36: Account Colours

**Why:** every account is shown with a colour. The app already owns ten named colours and their light and dark themes, so the server stores only the name where the user picks one. The catalog banks have colours of their own, kept as a light and a dark value, because the app cannot derive a readable dark colour from a brand colour.

**Two sources, never both:**
- **Account at a listed bank:** the colour is the catalog's (`banks.color_light` for text on white, `banks.color_dark` for text on `#121212`, both `#RRGGBB`), returned as `colorLight` and `colorDark` on every response, so a colour change shipped in a migration reaches existing accounts. The account stores no key, and a `colorKey` in the request is `400`. Moving an account to a listed bank drops its key.
- **Everything else (wallet, other bank, an older bank account without a code):** a `colorKey`, one of `blue`, `teal`, `green`, `yellow`, `orange`, `red`, `pink`, `purple`, `deep-purple`, `brown`; these are the app's own names and the app resolves them to colours. A key outside the list is `400`. Omitting it on `PUT` keeps the stored one; an account created or moved here without one is given the name the user's other active accounts use least. An "other" bank never takes a catalog colour, even if its code joins the catalog later. `colorLight` and `colorDark` are null.
- **Cash:** fixed to `green`, and a request that changes it is `400`; resending the stored value is fine.

**Responses.** Every account response carries `colorKey` (null for a listed bank) and `colorLight` and `colorDark` (null for everyone else). The `account` and `toAccount` objects on transactions and the `account` on goals carry all three. `GET /banks` returns each bank's `colorLight` and `colorDark`. The old free-text `colorLabel` no longer exists. Only the catalog banks have a light and dark pair: the app's ten names carry no hex here, since the app resolves them and their themes itself.

---

## 10. Screens-to-API Mapping

| Screen (Figma page) | API calls made |
|---|---|
| Splash / Onboarding (p2–3) | None |
| Sign Up (p4) | `GET /auth/invites/{token}` → `POST /auth/invites/{token}/signup` → `POST /auth/invites/{token}/verify-otp` (invite-only, see §6 Invites) |
| Sign In (p5) | `POST /auth/signin` |
| Forgot Password (from Sign In) | `POST /auth/forgot-password` → `POST /auth/reset-password`, then back to Sign In |
| Get Started — step 1 (p6) | `GET /accounts` |
| Get Started — step 2 (p7) | `GET /planned-amounts` |
| Get Started — step 3 (p8) | `GET /goals` |
| Dashboard — all states (p9–11) | `GET /dashboard` |
| Planned Amounts — empty (p21) | `GET /planned-amounts` ← **Phase 2** |
| Add Planned Amount (p22–23) | `GET /categories`, `POST /planned-amounts` ← **Phase 2** |
| Planned Amounts — list (p24–25) | `GET /planned-amounts` ← **Phase 2** |
| Goals — empty (p26) | `GET /goals` |
| Add Goal (p27) | `GET /accounts`, `POST /goals` |
| Goals — in progress (p28–29) | `GET /goals` |
| Cash Flow — empty (p30) | `GET /api/analytics/cashflow-summary?from=&to=`, `GET /transactions` |
| Add Entry — expense (p31) | `GET /categories`, `GET /accounts`, `POST /transactions` |
| Add Entry — income (p32) | `GET /categories`, `GET /accounts`, `POST /transactions` |
| Add Entry — transfer (p33) | `GET /accounts`, `GET /goals`, `POST /transactions` (with `goalAllocations` on a goal-linked withdrawal — v1.5.0, BR-19) |
| Cash Flow — with data (p34–36) | `GET /api/analytics/cashflow-summary?from=&to=`, `GET /transactions?from=&to=` |
| Accounts — empty (p37) | `GET /accounts` |
| Add Account (p38) | `POST /accounts` |
| Accounts — list (p39) | `GET /accounts` |

---

## 11. Deferred to Post-MVP

These items are consciously not part of the current MVP build. Listed here so research already done isn't silently lost.

**MVP is complete when:** sign up → add accounts → log transactions → track goals → see dashboard → see cashflow analytics works end to end on the frontend.

| Deferred item | Source | Why deferred | Revisit when |
|---|---|---|---|
| `PlannedAmount` module — entire entity, migration, API | Figma p21-25, spec §3.7 | Automation feature — enhances UX but not on the critical path for core cashflow tracking. `onboardingChecklist.plannedAmountsAdded` hardcoded `false` in Dashboard. | Phase 2, after MVP frontend is shipped. |
| Analytics — monthly breakdown `GET /analytics/monthly/{fy}/{month}` | §6 Analytics | Requires `MonthSummary` computation and caching layer to be meaningful. | Phase 2, together with MonthSummary. |
| Analytics — yearly view `GET /analytics/yearly/{fy}` | Cash Flow screen navigation | Year view is a Phase 2 navigation mode. Weekly and Monthly are MVP. | Phase 2, after monthly is working in frontend. |
| `MonthSummary` computation and caching | §3.10 entity exists in spec | `month_summaries` table DDL exists but no computation logic built. `is_dirty` flag mechanism designed but not implemented. | Phase 2, when historical analytics beyond the current period are needed. |
| LLM Insights `POST /insights/generate` | §6 LLM Insights | Requires local Ollama in Docker. Infrastructure not yet set up. Entire `llm/` module not built. | Phase 2, after Docker + Ollama are configured. |
| `CreditCard` entity — bank, card name, billing day, credit limit, carried/bill/carry-forward balance | Excel Accounts/Credit sheet | Structurally different from a simple balance-holding `Account` — has a billing cycle and rolling state across months. | After `Account` + `Transaction` MVP are working. |
| `CC_CREDIT` transaction type + `totalCreditBill` metric | TransactionType enum | No `CreditCard` entity to attach to. Credit card spend logged as normal expense; `REPAYMENT` covers paying off a card. | Together with `CreditCard` entity. |
| `Account.type` Savings/Current sub-classification | Original Excel data | App logic never behaves differently for Savings vs. Current — expressed informally via account `name`. | If a feature ever needs to behave differently per sub-type. |
| Multi-currency support beyond INR | Domain overview | `Account.currency` field exists, defaults to `INR`, no conversion logic. | If/when non-INR user base becomes real. |
| Goal `status` *automatic* transitions | Goal entity | Manual completion is live (BR-22, v1.5.0) via `POST /goals/{id}/complete`/`reopen`. Only *automatic* transitions (e.g. auto-complete the instant `currentProgress` reaches `targetAmount`) remain deferred. | Phase 2 Goal enhancements. |
| FD/RD (Fixed Deposits / Recurring Deposits) as account types | User discussion | Different financial instrument — lock-in, maturity, interest. Doesn't fit `Account` model. | Separate `Investment` module, post-MVP. |
| `BalanceAfter` snapshot per transaction | Analytics discussion | Considered and deliberately rejected in favour of `currentBalance - sumNetAfterDate` approach for period-end balance queries. No new column needed. | If performance profiling shows the aggregation approach is insufficient at scale. |
| Projected/forecast balance (`GET /planned-amounts/forecast?until=...` or similar) | BR-16 discussion — Excel template's month-to-month carry-forward | Genuinely valuable ("at this rate, you'll have ₹X by date Y"), but deliberately *not* built as future-dated `Transaction` rows (blocked by BR-16) — a forecast is a prediction, not a ledger fact, and the two must never share a table. Belongs on top of `PlannedAmount`: `currentBalance` + sum of active `PlannedAmount` occurrences due before the target date. Month-to-month balance carry-forward itself needs no new work — `account.currentBalance` (BR-05) already accumulates continuously with no monthly reset, unlike the Excel template's per-month-sheet structure. | Phase 2, after `PlannedAmount` is built. |
| `INCOME` crediting a goal directly | Goal allocation design discussion (v1.5.0) | Today only a TRANSFER can move money into or out of a goal (BR-07). Letting `INCOME` credit a goal directly would remove a "log income, then transfer to goal" two-step, but changes BR-07's arrival semantics and needs its own design pass. | Next enhancement iteration. |
| Goal-to-goal reallocation (including same-account, zero-cash-movement reallocation) | Goal allocation design discussion (v1.5.0) | Moving earmarked money between two goals — including two goals sharing one account, where no real balance actually moves — doesn't fit the existing TRANSFER model (BR-15 requires a real destination). Needs its own request/response shape, not an extension of `goalAllocations`. | After INCOME-to-goal crediting (above). |
| Editing a transaction's goal split without changing its amount | Discovered testing v1.5.0's tier-1 override | A dedicated "edit allocation" action, independent of the amount field, for correcting how an already-recorded transaction's fixed amount was split across goals (e.g. it should have been 100% Vacation, not half Emergency Fund) — distinct from BR-19's tiers, which only reconcile allocation against a *changing* amount. Purely additive: needs a new UI affordance and validation (sum of new split = existing amount, each goal's own bound), but doesn't change any existing tier's behavior. | Enhancement iteration, no urgency — doesn't block or alter anything shipped in v1.5.0. |
| Goal deleted while still referenced by a `transaction_goal_allocations` row | Raised during v1.5.0 test planning | `Goal` currently only supports soft delete (`isActive=false`, BR-10) with no hard-delete path, so this can't happen yet as a dangling foreign key — but worth confirming a soft-deleted goal's historical allocations still resolve sensibly (e.g. in `TransactionResponse.goalAllocations`) once a goal-archival UI exists. | If/when a hard-delete or archive UI for goals is built. |
| Overdraft-capable accounts (`balance < 0` as a valid, bounded state) | Raised during BR-19 delete-confirm testing | BR-19's hard ceiling treats any negative balance as categorically invalid for every account — correct for the cash/bank accounts MnyAce models today, but not for a real-world OD account, where going negative up to a credit limit is a designed state, not an error, typically reconciled by an automatic EOD settlement. Needs an `overdraftLimit` field (default `0`, so existing accounts are unaffected) changing the hard-ceiling comparison from `≥ 0` to `≥ -overdraftLimit`, plus a separate decision on how EOD auto-settlement fits an offline-first app with no always-on backend process. | Dedicated design pass, if/when OD accounts are prioritized — not a small extension of BR-19. |
| Transaction edit-lock (90-day / FY-boundary) | Raised during CI/CD hardening session | Considered and declined: `financialYear` is a categorization lens only (no filing/audit output depends on a period being closed), and each `User`'s data is fully isolated (no second party whose trust is at stake) — so there's no concrete thing left for a lock to protect. A lightweight frontend confirm-dialog (BR-13-shaped) is the fallback if self-correction friction is ever actually wanted. | If a real incident or external-output use case (e.g. a generated report) ever creates a reason to freeze a period. |

---

*MnyAce Domain Model & API Contract — v1.5.0*
*Backend MVP complete: auth (invite-only), accounts, transactions (with withdrawal-side goal allocation ledger), goals, dashboard, analytics.*
*PlannedAmount module, LLM insights, MonthSummary computation, yearly analytics — all Phase 2.*
*Analytics query model: plain `from`/`to` date range only, both required (an earlier planned `mode`/`anchor` MONTHLY/WEEKLY design was dropped before frontend integration — see v1.5.0 note below). Analytics module finalised: 4 cards (Income, Expense, Savings+rate, Debt Ratio). Balance card removed — account balance belongs on Dashboard, not in period-filtered cashflow view. Monthly breakdown deferred to Phase 2.*
*Transaction date vs. entry date distinction documented (§3.6): date = when money moved, createdAt = when logged. No speculative computed fields added (loggedLate removed — no screen consumer, not built speculatively).*
*BR-03 extended to cover TRANSFER edit/delete atomicity, not just creation, and fixed to be symmetric across source and destination account on both PUT and DELETE — previously only the source account was reversed, silently duplicating balance on the destination side on delete, and never correcting it at all on update.*
*BR-05 extended with implementation-order constraint for PUT: load old value before overwriting.*
*BR-06 extended with cross-month double-invalidation edge case on date edits.*
*BR-07 goal-progress reversal wired into PUT /transactions/{id} amount corrections — previously only applied on POST and DELETE, so editing the amount on a goal-linked TRANSFER left the goal's currentProgress stale.*
*BR-11 corrected to reflect actual intended behaviour: notes are editable via PUT for all transaction types except SETTLEMENT, not universally immutable as an earlier revision of this doc stated.*
*BR-13 added: transaction backdating warning (7-day threshold, non-blocking, frontend surfaces once per session).*
*BR-14 added: JwtAuthFilter now verifies the JWT's principal still exists before authenticating a request, closing a gap where a token for a deleted user was inconsistently handled per-endpoint (404 on some, silent empty success on others).*
*GET /transactions made pageable (default size 100), with hasPreviousMonthData/hasNextMonthData added for calendar and financial-year month-navigation UI.*
*GET /transactions gained a flowType=INCOME|EXPENSE filter for the Cash Flow screen, composing with the calendar/FY period filters and respected by the month-navigation hints.*
*to_account_id now always stored for a TRANSFER, not just when the destination was picked as a direct account — fixes a bug where deleting a goal-linked TRANSFER never reversed the goal's account balance, since the column was left NULL for that path. Schema CHECK constraint relaxed to match: a TRANSFER just needs to_account_id set, with to_goal_id as optional metadata rather than a mutually-exclusive alternative.*
*BR-07 extended to cover goal-progress decreasing when a TRANSFER's source account is itself goal-linked (withdrawal), not just increasing on arrival — previously only createTransaction's arrival path was wired up, so withdrawing from a goal account never corrected its currentProgress.*
*BR-15 added: POST /transactions rejects a TRANSFER whose destination resolves to the same account as the source, whether reached via toAccountId or toGoalId — closes a gap where transferring into one's own goal-linked account inflated currentProgress with no real balance movement.*
*GET /accounts and GET /accounts/{id} gained a response-only goalLinked flag, resolved via the same active/non-completed goal rule as BR-12, batch-computed for the list endpoint to avoid an N+1 query per account.*
*GET /transactions sort param clarified as Spring Data's property,direction convention — a separate direction param was silently ignored (Spring defaults to ascending when sort has no embedded direction), which was the root cause of a list appearing unsorted despite an explicit direction being sent.*
*Dashboard balancePercentage design note added (§6): confirmed as an intentional solvency/safety-margin indicator (totalBalance ÷ this-month's-income, can exceed 100%), directly inherited from the original Excel template's TOTAL BALANCE cell formula and its hand-tuned conditional-formatting thresholds — not a bug, and not to be reworked into a bounded battery-style gauge. Display bands (>30 green, 20–30 amber, ≤20 red) are frontend-only, no backend change.*
*BR-16 added: transaction dates cannot be in the future, hard-blocked on both POST and PUT — closes a gap where a future-dated entry silently understated currentBalance today, since balance effects apply immediately on creation (BR-05). Deliberately asymmetric with BR-13 (backdating is warned, not blocked; postdating has no equivalent real-world justification). Future balance projection/forecasting noted as a legitimate but separate, deferred idea (§11) — belongs on PlannedAmount as a computed forecast, never as a future-dated Transaction row; month-to-month balance carry-forward itself needs no new work since currentBalance already accumulates continuously with no monthly reset.*
*BR-17 added: categories can now be isInternal (new seed row cat-35 "Opening Balance"), hidden from GET /categories and rejected identically to a nonexistent category (not a distinguishable error, matching /auth/signin's enumeration-safety precedent) if a client tries to submit one via POST/PUT /transactions. BR-01 switched from sharing Adjustment (cat-02) with BR-02 to this new dedicated category, making the two distinguishable by a stable foreign key instead of by matching notes text — closes the loop that made the balancePercentage fix below possible.*
*Dashboard balancePercentage extended to add this month's Opening-Balance-categorized SETTLEMENT total to the denominator (previously totalIncomeThisMonth alone, which read as a false 0%/critical on onboarding day before any INCOME transaction existed) and now returns null instead of 0 when the denominator is zero — null meaning "not enough data," distinct from the low/red display band. savedThisMonth corrected to sum only TRANSFER rows with toGoalId set — a plain account-to-account transfer no longer inflates it. BR-02's balance-adjustment notes now format both amounts through stripTrailingZeros().toPlainString() so they never show mismatched decimal precision on one side.*
*GET /transactions month-navigation hints replaced: hasPreviousMonthData/hasNextMonthData (booleans, adjacent-month-only) → previousPeriod/nextPeriod (resolved period objects, or null). Root cause: BR-13 backdating can leave empty months between "now" and an older backdated entry, and the boolean check only ever looked at the literally-adjacent month — the arrow would disable at the first empty month, permanently hiding real data beyond it. The new fields resolve to the nearest period that actually has data, skipping gaps automatically; calendar lens does this via a single indexed date-range query, FY lens via a bounded (24-step) walk through FinancialYearUtil.previous/next to avoid guessing which century a two-digit FY label belongs to. The now-unused PeriodFilter record and resolvePeriod method were removed as part of this change; the previously-dead hasData helper is now used by the FY-lens walk. cat-35's icon changed 🏁 → 🏛️. Verified integrated on the frontend.*
*New GET /transactions/available-periods: returns every year and month (calendar lens only) that has at least one transaction, powering a year-based month picker as a companion to the smart-skip arrows — for genuinely distant backdating where even a smart-skip arrow means several clicks. Deliberately returns the full years+months structure in one response rather than a per-year `?year=` param, since total data volume is small for a single-user app; "default to current year" is left to the frontend, which already knows what year "today" is.*
*v1.4.0: Onboarding is invite-only now — see BR-18.*
*v1.5.0: Goal allocation ledger added, covering both trigger points of the originally reported regression. BR-19 (transaction side): a TRANSFER drawing from a goal-linked account beyond its free balance records which goal(s) it drew from via a new transaction_goal_allocations table, replacing the previous singular per-account goal assumption. Four-tier reconciliation on amount edits (explicit > reuse-if-valid > drop-if-unneeded > ask). Structured 400 payload (freeBalance/shortfall/availableGoals) added for the insufficient-balance case. Goal allocation increases now capped at targetAmount, mirroring the existing cap on decreases at currentProgress. BR-20 (balance-correction side): a downward PUT /accounts/{id} correction below an account's earmarked goal total now requires (and applies) an explicit goal reduction, reusing BR-19's structured payload and per-goal guard, with a single validate-or-commit check rather than BR-19's tiers, since each correction is a standalone SETTLEMENT/Adjustment event, never an edit to a prior one. Both halves verified end-to-end (create/update/delete, all four tiers, both account- and goal-level guards, plus BR-20's upward/no-op/insufficient/over-reduction/per-goal-guard cases) against real data before shipping. Hardened the same day, still v1.5.0: BR-20's guard tightened from "at least the shortfall" to exactly the shortfall, after testing showed over-allocation could silently deflate goal progress beyond what a correction actually required; GoalAllocationItem.amount gained a positivity constraint with @Valid cascading into it from all three request DTOs — a gap that would have surfaced as an opaque 500 rather than actual corruption, since transaction_goal_allocations' own CHECK(amount > 0) and the @Transactional rollback it triggers already prevented persistence; a goalAllocations list can no longer repeat the same goalId, same reasoning against the table's UNIQUE(transaction_id, goal_id); PUT /accounts/{id} now returns a warning instead of silently discarding an unnecessary goalAllocations selection; and GlobalExceptionHandler's validation-error messages dropped their technical field-path prefix, since every constraint message across the API already reads as a complete sentence on its own. Frontend integration surfaced one more real gap the same day: Dashboard's savedThisMonth and Analytics' cashflow-summary savings were both still the original gross TRANSFER-to-goal figure, exactly the "deliberately not netted... if ever needed later" case the v1.4.0 note had flagged and deferred — now that the allocation ledger exists, both were corrected to subtract GoalAllocationService.sumWithdrawalsByDateRange/sumWithdrawalsByCalendarMonth from the gross deposit sum, so a same-period BR-19/BR-20 withdrawal now visibly reduces reported savings instead of vanishing from the metric. Dashboard's savingsMessage was corrected alongside it: a sub-rupee remaining amount (now realistic once real paise are being netted) previously floored to a nonsensical "You can save ₹0 today!" — fixed with a sub-₹1 "already met" threshold — and the remaining-amount branch switched from FLOOR to CEILING so it never understates what's actually needed to hit the exact target.*
*v1.5.0 (same day): GET /transactions gained from/to date-range filtering (inclusive both ends, via a new TransactionSpecifications.inDateRange) to close a gap where only calendarYear/calendarMonth and financialYear/financialMonth existed and there was no way to filter by week. calendarYear/calendarMonth and financialYear/financialMonth are retained unchanged, since they carry real FY-math and smart-skip-navigation logic a client shouldn't reimplement; combining from/to with either legacy pair now returns 400 rather than silently picking one, and from/to must be supplied together with from <= to. GET /analytics/cashflow-summary's originally-planned mode/anchor (MONTHLY/WEEKLY) + CUSTOM query design was dropped before any frontend integration, in favor of the same plain from/to contract, once designing the transactions-side fix showed the mode-resolution logic (Monday-Sunday, 1st-to-last-day) was a one-line client computation with no business rule behind it — not worth maintaining server-side, especially since WEEKLY mode would have had no smart prev/next navigation anyway, unlike calendarYear/calendarMonth. Both endpoints now require from/to together and reject from > to with a consistent ApiException-shaped 400, not a framework-default error body. Embedding these KPIs directly into GET /transactions's response (considered, then shelved, during this same investigation) was deliberately deferred rather than built — parked for if/when a dedicated performance-metrics feature needs both the transaction rows and their aggregate in one call.*
*v1.5.0 (same day): GET /transactions/available-periods gained earliestTransactionDate (a single MIN(date) across the user's transactions, null if none exist), giving the frontend the back-navigation boundary that the new from/to query model has no smart-skip logic of its own to provide. One shared value serves both GET /transactions and GET /analytics/cashflow-summary, since the latter has no data independent of the transactions table — there's no separate "earliest date analytics has" to compute. Used two ways on the frontend: gating the back arrow directly, and truncating a per-month week-list picker's earliest month at this exact date rather than at that month's calendar start, since monthsByYear only proves a month has some data, not that every week within it does.*
*v1.5.0 (same day): introduced ApiErrorCodes, a small constant class for the few errors the frontend needs to branch on programmatically rather than just display — every ApiException had carried the same code as its HTTP status regardless of which business rule fired, forcing the client to pattern-match on free-text messages. GOAL_ALLOCATION_SHORTFALL is the first code, covering the three call sites that already shared the InsufficientFreeBalanceDetails payload (POST /transactions create, PUT /transactions/{id} tier 4, PUT /accounts/{id} balance correction) — one code for one situation with one correct frontend reaction, not a code per message. This surfaced a real bug in tier 4: it had been returning the prior allocation unchanged and relying on a generic downstream guard to reject it, which threw a plain "cannot exceed transfer amount" message with no structured details — correct wording for tier 1's case (client submitted a bad allocation) but wrong and unhelpful for tier 4 (the system reused a stale allocation the client never sent). Fixed so tier 4 throws directly with the correct code, a message that explains the previous allocation no longer fits, and the same structured payload create uses, computed fresh against the new amount. Verified end-to-end: the shortfall error now returns correctly, an explicit resupply (tier 1) succeeds, and — confirming no regression — increasing the amount once free balance exists still falls through to tier 2 silently, unchanged, with no error or warning.*
*v1.5.0 (same day): Goal target/timeline editing hardened — see BR-21/22/23. `accountId` now locked once a goal carries progress; `startDate` made immutable; `endDate` editable in either direction with today-or-later and 1-month-gap checks; `targetAmount` floored at `currentProgress` on edit. Month arithmetic throughout goals (gap checks, monthsRemaining, both savings-pace fields) switched to a calendar-month convention that ignores day-of-month, matching how a loan tenure reads in practice. The original single `monthlySavingsRequired` field split into a frozen `plannedMonthlySavings` (targetAmount / totalMonths, ignores progress, re-baselined only on a targetAmount/endDate edit) and a live `currentMonthlySavingsRequired` (recomputed from today on every read) — previously both were the same progress-subtracting formula under different names, so the "planned" figure silently drifted with every deposit instead of staying a fixed reference. `status` lifecycle implemented for the first time via POST /goals/{id}/complete (only once currentProgress >= targetAmount) and POST /goals/{id}/reopen; a COMPLETED goal is now locked from PUT edits. A TRANSFER crediting a goal via toGoalId now also clamps to the goal's own remaining headroom (targetAmount - currentProgress), not just the destination account's free balance, closing a path where an oversized transfer could push currentProgress past targetAmount.*
*Next: Analytics module frontend integration → Ionic frontend migration (Strapi → MnyAce Spring Boot API).*
</content>
