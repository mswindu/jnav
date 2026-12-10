# Before / after

Contents: 1. Interface + factory for one implementation · 2. Strategy objects → switch · 3. Builder → record ·
4. Over-split method → linear method · 5. Pass-through layer · 6. Comments · 7. Errors

## 1. Interface + factory for one implementation

Before: three types and an indirection for one behaviour.

```java
public interface PriceCalculator { BigDecimal total(Order order); }

public class DefaultPriceCalculator implements PriceCalculator {
    public BigDecimal total(Order order) { ... }
}

public class PriceCalculatorFactory {
    public static PriceCalculator create() { return new DefaultPriceCalculator(); }
}

BigDecimal total = PriceCalculatorFactory.create().total(order);
```

After: one class; add the interface the day a second implementation exists.

```java
final class PriceCalculator {
    BigDecimal total(Order order) { ... }
}

BigDecimal total = new PriceCalculator().total(order);
```

If the calculation needs collaborators (a tax table, a clock), they go into its constructor. If it needs none, a
method on the class it is about (`order.total()` on the `Order` record) is simpler still.

## 2. Strategy objects → switch

Before:

```java
interface ShippingStrategy { BigDecimal cost(Parcel p); }
class StandardShipping implements ShippingStrategy { ... }
class ExpressShipping implements ShippingStrategy { ... }
Map<ShippingType, ShippingStrategy> strategies = Map.of(STANDARD, new StandardShipping(), EXPRESS, new ExpressShipping());
BigDecimal cost = strategies.get(parcel.type()).cost(parcel);
```

After: the whole rule is visible in one place, and the compiler checks that every type is handled.

```java
static BigDecimal shippingCost(Parcel p) {
    return switch (p.type()) {
        case STANDARD -> p.weightKg().multiply(STANDARD_PER_KG);
        case EXPRESS -> p.weightKg().multiply(EXPRESS_PER_KG).add(EXPRESS_FEE);
    };
}
```

Keep separate classes only when each branch is large, has its own state, or is supplied by someone else.

## 3. Builder → record

Before: a hand-written builder for four fields.

```java
Endpoint e = Endpoint.builder().host("repo").port(443).path("/maven2").secure(true).build();
```

After:

```java
enum Scheme { HTTP, HTTPS }

record Endpoint(Scheme scheme, String host, int port, String path) {
    Endpoint {
        if (port <= 0) throw new IllegalArgumentException("port must be positive: " + port);
    }
}

Endpoint e = new Endpoint(Scheme.HTTPS, "repo", 443, "/maven2");
```

A builder pays off for many optional fields or a public API that must evolve; not for a value object.

## 4. Over-split method → linear method

Before: the reader jumps through five methods to learn that a line is parsed. (Same behaviour after: a refactoring
does not add checks; if a missing one looks like a bug, say so instead.)

```java
Dependency parse(String line) {
    String trimmed = trim(line);
    validate(trimmed);
    String[] parts = split(trimmed);
    return build(parts);
}
private String trim(String s) { return s.strip(); }
private void validate(String s) { if (s.isEmpty()) throw new IllegalArgumentException("empty line"); }
private String[] split(String s) { return s.split(":"); }
private Dependency build(String[] p) { return new Dependency(p[0], p[1], p[2]); }
```

After: one method, read once.

```java
/** Parses {@code group:artifact:version}. */
static Dependency parse(String line) {
    String s = line.strip();
    if (s.isEmpty()) throw new IllegalArgumentException("empty line");
    String[] p = s.split(":");
    return new Dependency(p[0], p[1], p[2]);
}
```

## 5. Pass-through layer

Before: a service whose methods only forward.

```java
class UserService {
    private final UserRepository repo;
    User find(long id) { return repo.find(id); }
    void save(User u) { repo.save(u); }
}
```

After: call `UserRepository` directly. A service earns its place when it holds a rule of its own (validation
across entities, a transaction, a policy), and then it is named after that rule.

## 6. Comments

```java
// Before: says what the code already says
// increment retries
retries++;

// After: says why the code is the way it is
// Windows keeps the jar locked while a JVM has it open: retry instead of failing the update.
retries++;

// Odd behaviour, reason unknown: state the fact, do not invent a reason ("refunds", "gross sales")
// Negative amounts are not added to the total (kept as found; reason unknown).
if (amount.signum() >= 0) total = total.add(amount);
```

## 7. Errors

```java
// Before: the cause is lost and the caller learns nothing
try {
    return Files.readString(path);
} catch (IOException e) {
    log.error("error", e);
    return null;
}

// After: the expected failure names the value and the fix; other I/O errors go to the caller
String readConfig(Path path) throws IOException {
    try {
        return Files.readString(path);
    } catch (NoSuchFileException e) {
        throw new IllegalArgumentException("config file does not exist: " + path
                + " (check the path passed with --config)", e);
    }
}
```
