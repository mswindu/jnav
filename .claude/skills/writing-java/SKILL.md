---
name: writing-java
description: >-
  Writes, refactors and reviews Java (17+) that a person can read top to bottom and maintain: concrete code over
  speculative abstraction, deep classes, linear methods, records and switch, names from the domain, comments that
  say why. Use when writing, changing, refactoring or reviewing Java code, Java diffs or pull requests, or when asked
  to make Java code simpler, cleaner, more readable or less over-engineered. Not for Kotlin, Groovy or Scala.
---

# Writing Java people can maintain

The goal is code a new reader understands on the first pass, top to bottom, without jumping between files. Every
abstraction, layer and indirection costs the reader something; it must pay that back now, not "later". When this
skill and the project's own rules (CLAUDE.md, existing conventions) differ, the project wins.

## 1. Abstractions must earn their place

Default to concrete code: a class that does the job, called directly.

- **Interface**: only with two or more real implementations today, or at a true boundary (plugin point, a public API
  that others implement). Not for a single implementation, not "for testing", not "for flexibility".
- **Framework contracts are not your abstractions.** Keep the interfaces, non-final classes and mutable entities a
  framework requires: Spring Data repositories, JPA entities, proxied Spring beans, Feign/JAX-RS clients.
- **No speculative structure**: no factory for one product, no builder for a value with a few fields, no strategy
  objects where a `switch` over an enum reads fine, no generic `<T>` used with one type, no option nobody sets,
  no hook "in case we need it". A spec that says "later we might…" is not a reason to build for it now.
- **No pass-through layers**: a class or method that only forwards to another adds a name, not value. Inline it.
- **Deep, not shallow**: a class should hide real work behind a small surface. Many tiny classes with one method
  each spread one idea across files; keep an idea in one place.
- **Duplication**: two similar blocks are fine. Extract on the third, and only if they change for the same reason.
- **Removing an abstraction is a valid refactoring.** When asked to simplify, collapse interface + single impl,
  factories and wrappers into plain classes and calls.

## 2. Methods read like a short story

- A method reads top to bottom: guard clauses and early `return` first, then the main path. Keep nesting to two
  levels; three is a smell.
- A 30–50 line method that goes straight through is better than eight 4-line methods the reader has to chase.
  Extract a method when the piece has a name that saves reading its body, is reused, or is a clearly separate step.
  Beyond ~60 lines, or when a block needs a comment saying *what* it does, extract that block under that name.
- Four or more parameters that travel together become a record. No bare `true`/`false` arguments whose meaning is
  invisible at the call site: use an enum or two well-named methods.
- Return an empty collection, not `null`; `Optional` only as a return type.

## 3. Data and types

- Use only what the project's Java release allows: check `maven.compiler.release`/`<release>` or the Gradle
  toolchain. Records need 16, sealed types 17, pattern matching for `switch` 21.
- Data carriers are `record`s. Closed sets are `enum`s; `sealed` interfaces with records only when there are
  several shapes of data and you `switch` over them.
- Check `null` once, at the boundary (`Objects.requireNonNull` in a constructor or a record's compact constructor).
  Do not re-check a value that is already validated or dereferenced.
- Prefer immutability: `final` fields, `List.of`/`List.copyOf`, no setters unless something must change.
- Prefer a plain `for` loop to a stream chain when the loop reads easier (several steps, early exit, checked
  exceptions). `var` only when the type is obvious from the right-hand side.

## 4. Classes and packages

- Classes are `final` unless designed for inheritance (or a framework needs to subclass them).
- Pure functions without collaborators: `static` methods in a class named after their subject. Code that uses a
  clock, an I/O client or a repository gets it through the constructor and keeps it in a `private final` field.
- Smallest visibility that works: `private`, then package-private, `public` only for what other packages use.
  Helper types used by one class are nested (`private record`, `private enum`) in it.
- Package by feature (what the code is about), not by layer or by kind (`utils`, `models`, `managers`).
- No `Manager`, `Helper`, `Util(s)`, `Impl`, `Data`, `Info` names: name a class after its job or the thing it
  represents. Names come from the domain, the same word for the same thing everywhere; short names only in short
  scopes, or where they are the codebase's own convention.

## 5. Comments

- Say why: the constraint, the non-obvious decision, the platform quirk it works around, what would break. Never
  restate what the next line does.
- **Write only a why you know** — from the code, the task, a commit, an issue. Never invent a business reason. When
  behaviour looks odd and the reason is unknown, state the fact and keep the behaviour:
  `// Negative amounts are not added to the total (kept as found; reason unknown).` — and tell the user.
- Public classes and methods get a one-sentence Javadoc saying what they are for; private code gets comments only
  where a reader would stop and wonder.
- No commented-out code, no change history, no `TODO` without the reason or the condition to do it.

## 6. Errors

- Fail early with a message that names the value and, if known, what to do: `"no such file: " + path` beats
  `"invalid input"`.
- Catch the narrowest exception, at the place that can do something about it. Do not catch just to log and
  rethrow, and never swallow silently — if ignoring is right (best effort), say why in a comment.
- Checked exceptions the caller cannot handle are wrapped once (e.g. `UncheckedIOException`), not declared through
  every layer.

## 7. Changing existing code

- **A refactoring keeps behaviour identical**: output, quirks, error cases. Suspected bugs are reported to the user,
  not silently fixed and not explained away.
- Match the surrounding code's style, even where this skill would differ; consistency reads better than mixing.
- Smallest change that solves the problem. Do not reformat, rename or "clean up" unrelated code in the same change.
- Delete code your change made dead; do not leave both old and new paths.
- A new dependency must save substantial code or risk; the JDK goes first.

## 8. Tests

- Test behaviour through the entry points the code is used by, with small synthetic inputs built in the test.
- No mocks of your own classes: pass real objects or plain data; fakes only at real boundaries (network, clock).
- One behaviour per test, named after it (`skipsCommentedReferences`).

## Review checklist

When writing or reviewing, go through this list and fix (or, in a review, report) what fails:

- [ ] Every interface has 2+ implementations, sits at a real boundary, or is required by a framework.
- [ ] No factory, builder, strategy, wrapper, generic or option that serves only one case.
- [ ] Each method reads top to bottom; nesting ≤ 2; extractions have names worth their indirection.
- [ ] Data is in records/enums within the project's Java release; nulls are checked once, at the boundary.
- [ ] Visibility is minimal; classes are `final`; no `Manager`/`Helper`/`Util`/`Impl`/`Data`/`Info` names.
- [ ] Comments explain a known why; nothing invented.
- [ ] Errors say what failed and what to do; nothing swallowed silently.
- [ ] A refactoring keeps behaviour; the diff touches only what the task needs and matches the surrounding style.

Before/after examples of these rules: [examples.md](examples.md).
