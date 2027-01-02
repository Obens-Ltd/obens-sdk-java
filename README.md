# obens-sdk (Java)

Source: https://github.com/Obens-Ltd/obens-sdk-java

Push your farmers, facilities and partners to the Obens platform under **your own ids**, and translate ids both ways.
Java 17+, one dependency (Jackson). Uses the JDK `HttpClient`.

```xml
<dependency>
  <groupId>so.obens</groupId>
  <artifactId>obens-sdk</artifactId>
  <version>0.1.0</version>
</dependency>
```

## How it fits together

Six small pictures of what happens behind the SDK (Mermaid diagrams, GitHub draws them).

### The big picture

Your system keeps its own ids. The SDK sends records with those ids to the platform; the platform stores its own id
next to yours and can translate either way.

```mermaid
flowchart LR
  subgraph yours["Your system"]
    DB[("Your database<br/>farmers, orchards, partners")]
    APP["Your code<br/>+ Obens SDK"]
    DB --> APP
  end
  APP -- "HTTPS + X-API-KEY<br/>PUT / bulk by your id" --> API["Integration API<br/>/v2/core/integration"]
  subgraph obens["Obens platform"]
    API --> ST[("Platform records<br/>farmers, facilities")]
    API <--> MAP[("Id table<br/>your id &harr; platform id")]
  end
```

### What an API key is allowed to touch

A key is bound to **one account in one workspace**. It can only see that account's records (plus accounts that
delegated to it, see below). Farmers live in an **element** (a list with its own custom form); facilities (orchards,
plots...) belong to a farmer.

```mermaid
flowchart TD
  W["Workspace"] --> A["Account<br/>(your company)"]
  K["API key obk_...<br/>acts as this account in this workspace"] -.-> A
  A --> E["Element<br/>a list + its custom form<br/>e.g. 'Farmers'"]
  E --> F1["Farmer<br/>externalId: farmer-42"]
  E --> F2["Farmer<br/>externalId: farmer-43"]
  F1 --> O1["Facility<br/>externalId: orchard-12"]
  F1 --> O2["Facility<br/>externalId: orchard-13"]
  F2 --> O3["Facility<br/>externalId: orchard-12"]
  A --> AF["Facility of the account itself"]
```

Notice `orchard-12` twice: a facility id is unique **per owner**, so the same id under two farmers is two different
facilities. Farmers have their own id space, facilities have theirs.

### One push, step by step

The first push of an id creates the record, every later push updates it. That is why retries and full replays never
create duplicates.

```mermaid
sequenceDiagram
  participant You as Your code (SDK)
  participant API as Integration API
  participant DB as Platform records
  participant Map as Id table

  You->>API: PUT sub-actors/farmer-42 (name, elementId, data)
  API->>API: check key (revoked? expired?)
  API->>Map: is "farmer-42" known for this account?
  alt first time
    API->>DB: create farmer
    API->>Map: store farmer-42 -> platform id
    API-->>You: CREATED + platform id
  else already known
    API->>DB: update the same farmer
    API-->>You: UPDATED + platform id
  end
  Note over You,API: A facility push names its farmer with<br/>subActorExternalId, so the farmer must be pushed first.
```

### Load once, then push changes

```mermaid
flowchart LR
  A["Initial load<br/>init(all rows)<br/>in chunks of 200-500"] --> B{"Any failures<br/>in the report?"}
  B -- yes --> C["Fix the rows<br/>run init again<br/>(done rows are updated, not duplicated)"]
  C --> B
  B -- no --> D["Live: push / pushMany / remove<br/>from your save hook or queue"]
  D --> D
  E["Nightly or after an outage:<br/>replay the whole table"] -.-> A
```

### Acting for other accounts (delegation)

If other accounts have delegated to the key's account (a cooperative and its members, for example), the same key can
act on them. Each account has its **own** id space, so `farmer-42` of the cooperative and `farmer-42` of a member are
different farmers.

```mermaid
flowchart TD
  K["Your API key"] --> C["Your account<br/>(cooperative)"]
  C -- "delegated" --> M1["Member account 1"]
  C -- "delegated" --> M2["Member account 2"]
  C --- I0[("Own ids:<br/>farmer-42 &rarr; farmer A")]
  M1 --- I1[("Ids of member 1:<br/>farmer-42 &rarr; farmer B")]
  M2 --- I2[("Ids of member 2:<br/>farmer-42 &rarr; farmer C")]
```

A revoked delegation answers `403` on the next call.

### Matching accounts that already exist

Accounts are shared between clients, so an account cannot carry your id. You **link** your id to it; the link is
private to your account.

```mermaid
flowchart LR
  subgraph yours["Your ids"]
    S["supplier-9"]
  end
  subgraph obens["Platform"]
    AC["Existing account<br/>66f0aa..."]
  end
  S -- "link (private to your account)" --> AC
  S2["another client's id<br/>'sup-001'"] -. "their own, separate link" .-> AC
```

## 1. Get an API key

In the platform: **Settings → API keys → Create key**. Pick the account and workspace it acts as. The secret
(`obk_...`) is shown **once**, store it like a password. Keys can be revoked or set to expire.

## 2. Connect

```java
var client = ObensClient.builder("https://api.obens.so/v2/core", System.getenv("OBENS_API_KEY")).build();

System.out.println(client.whoami());    // Whoami[keyId, keyName, accountId, workspaceId]
System.out.println(client.elements());  // the lists farmers can be created in -> you need one id
```

Transient failures (timeouts, 429, 5xx) are retried with backoff (`.maxRetries(..)`, `.retryDelay(..)`,
`.timeout(..)` on the builder). Every call is an upsert, so a retry or a replay never duplicates a record.

## 3. Write a mapper

A mapper turns **your** record into what the platform expects. A dotted key builds a nested object, a `null` value is
left out so an update never blanks a field.

```java
record Farmer(String id, String firstName, String lastName, String village, String sex) {}

Mapper<Farmer> mapFarmer = Mapper.<Farmer>builder()
    .field("externalId", Farmer::id)                       // YOUR id: required, the key of the mapping
    .field("name", f -> f.firstName() + " " + f.lastName())
    .field("address", Farmer::village)
    .field("gender", f -> "F".equals(f.sex()) ? "FEMALE" : "MALE")
    .constant("elementId", FARMERS_ELEMENT)
    .constant("type", "FARMER")
    .build();
```

Any `Function<R, Map<String, Object>>` works too.

## 4. Initial load

```java
var farmers = client.syncer(Syncer.Kind.SUB_ACTORS, mapFarmer, 200, r -> System.out.println(r.total()));

SyncReport report = farmers.init(allFarmers);   // an Iterable, or an Iterator over a cursor to stream a big table
System.out.println(report.created() + " created, " + report.updated() + " updated, " + report.failed() + " failed");
report.failures().forEach(f -> System.out.println(f.externalId() + ": " + f.error()));
```

One bad row never stops the load; it is listed in `failures()`. Run `init` again after fixing them: rows already
pushed are updated, not duplicated.

## 5. Push changes

```java
farmers.push(farmer);               // one change: call it from your save hook / queue consumer
farmers.pushMany(changedFarmers);   // a batch of changes
farmers.remove(farmer);             // delete (soft: the platform keeps the record)
```

Facilities work the same way:

```java
var facilities = client.syncer(Syncer.Kind.FACILITIES, Mapper.<Site>builder()
    .field("externalId", Site::id)
    .field("info.name", Site::title)
    .field("coordinates", s -> Map.of("type__", "Point", "latitude", s.lat(), "longitude", s.lng()))
    .build());
```

### Facilities of a farmer

A farmer can own many facilities (orchards, plots...). Give the farmer's external id in `subActorExternalId` and the
facility belongs to that farmer. The farmer must have been pushed first. A facility's id is unique **per owner**, so
read it back with the same farmer:

```java
Mapper.<Site>builder().field("externalId", Site::id).field("subActorExternalId", Site::farmerId).field("info.name", Site::title)
client.facilities().get("orchard-12", "farmer-42");
```

## 6. Match your ids to platform ids

```java
var ids = client.idMap(MappingType.SUB_ACTOR).load();    // SUB_ACTOR | FACILITY | ACCOUNT
ids.internal("farmer-42");                               // Optional<String>: the platform id
ids.external("66f0c0...");                               // Optional<String>: your id

// link one of your partners to an account that already exists on the platform
client.accounts().link("supplier-9", "66f0aa...");
```

### Custom fields

```java
var fields = client.subActorSchema(elementId); // [{name, staticId, type, writable, choices}]
```

Put plain values in `data`, keyed by field `name` or `staticId`:

```java
Mapper.<Farmer>builder()
    .field("externalId", Farmer::id)
    .field("name", Farmer::fullName)
    .constant("elementId", ELEMENT_ID)
    .field("data", f -> Map.of("Crop", f.crop(), "Area (ha)", f.area()))
    .build();
```

Choices accept an option's id, label or value; quantities are `Map.of("value", 1, "unit", "kg")`; dates are
`yyyy-MM-dd`. File, image, table and formula fields can't be written. A bad key or value fails that record with a
message listing every problem; nothing is written for it.

## Production tools, workers, social fund and living wage

Besides farmers and facilities the same client pushes the production tools (`machines()`, `containers()`, `people()`, `tools()`, `transport()`)
and the sustainability data (`workers()`, `socialFundDocuments()`, `revenues()`). Each is a `Resource` with `upsert`, `bulk` and `get`, and
`client.syncer(Syncer.Kind.X, mapper)` gives `init`, `push` and `pushMany` like for farmers. You push the same flat map everywhere:
`externalId` plus the fields (see the integration docs for the fields of each kind).

```java
var machines = client.<Map<String, Object>>syncer(Syncer.Kind.MACHINES, Mapper.<Map<String, Object>>builder()
        .field("externalId", m -> m.get("id")).field("name", m -> m.get("title")).build());
machines.init(machineRows);

var workers = client.<Map<String, Object>>syncer(Syncer.Kind.WORKERS, Mapper.<Map<String, Object>>builder()
        .field("externalId", m -> m.get("id")).field("fullName", m -> m.get("name")).build());
workers.init(workerRows);

// a file stored on the platform: ask for a slot, then send the bytes to its uploadUrl
var slot = client.containers().fileSlot("ibc-07", "technical-file");
```

Workers, social fund and living wage live on the sustainability api (`Builder.sustainabilityUrl`, default: the base url with `/v2/core`
swapped for `/v2/sustainability`). Only farmers and facilities can be removed with `syncer.remove`; nothing else is deleted through the API.

## Delegated accounts

If other accounts have delegated to the key's account, the same key can act on them: create their farmers and
facilities, link their partners and read their id tables.

```java
List<AccountRef> accounts = client.accounts().accessible();      // the key's own account first
var coop = client.forAccount(accounts.get(1).id());              // every call on `coop` acts as that account

coop.syncer(Syncer.Kind.SUB_ACTORS, mapFarmer).init(coopFarmers);
```

Each account has its **own** id space: `farmer-42` of one account and `farmer-42` of another are different farmers.
A revoked delegation stops working on the next call (`403`).

## Batches, transactions and form data

Batches and transactions live in the trace api. The client finds it by itself (`/v2/core` becomes `/v2/trace`; set
`traceUrl` to override), reads the workspace id from the key once and sends it on those calls. Pushes are upserts by
**your** id, like farmers, but they **wait for the platform to finish creating** the record (a few seconds), so the
timeout for them is longer (90 s) and `bulk` pushes one after the other and reports failures per item.

```java
// a batch of your own account
client.batches().upsert(Map.of(
        "externalId", "lot-2026-001", "elementId", elementId, "productionMethodId", methodId, "name", "Olives, lot 1",
        "quantity", Map.of("value", 1200, "unit", "KG"), "productionDate", "2026-11-02",
        "data", Map.of("Moisture", 11.5, "Variety", "Picholine")));

// a purchase from one of your farmers (by your id)
client.transactions().upsert(Map.of(
        "externalId", "collect-8841", "elementId", elementId, "subActorExternalId", "farmer-42", "date", "2026-11-03",
        "collected", Map.of("name", "Olives", "quantity", Map.of("value", 300, "unit", "KG"),
                "facilityExternalIds", List.of("orchard-12")),
        "unitPrice", Map.of("value", 4.2, "unit", "MAD"), "progress", "EXECUTED"));

// a transfer of batches you pushed to an account you linked
client.transactions().upsert(Map.of(
        "externalId", "ship-17", "elementId", elementId, "supplierId", me.accountId(), "clientExternalId", "buyer-7",
        "date", "2026-11-10",
        "batches", List.of(Map.of("batchExternalId", "lot-2026-001", "quantity", Map.of("value", 500, "unit", "KG")))));
```
`data` is the form by field name; `batches.schema(...)` / `transactions.schema(...)` list the names and choices. A
purchase from a farmer creates the batch and the transaction together; a transfer names the supplier's batches by the id you
gave them. A transfer can name `receivingfacilityexternalids` (your facility ids): the facilities that received the goods, used as the point of a batch that was bought but never processed. Parties, batches and quantities of an existing transaction do not change; name, date, progress, prices and
`data` do. Read with `get` (the full record), `list` (a page, by element) and `data` (what the form holds, by field name). Not covered yet: deleting. See the api guide for every field.

A purchase can also fill the batch's own form: `collected.data` (by field name or `staticId`, with `collected.productionMethodId` on
creation). A file field takes a `FileSource`: the SDK pushes the purchase, uploads each file to the field's own address
(`POST /integration/batches/{externalId}/files/{field}?owner-id=` hands it out, signed), then pushes again with the stored links. One file
per field. `client.syncer(Syncer.Kind.TRANSACTIONS, mapper)` loads and replays purchases like any other kind.

```java
client.transactions().upsert(Map.of(
        "externalId", "collect-8841", "elementId", elementId, "subActorExternalId", "farmer-42", "date", "2026-11-03",
        "collected", Map.of("name", "Olives", "quantity", Map.of("value", 300, "unit", "KG"), "productionMethodId", methodId,
                "data", Map.of("Harvest year", "2026-01-01", "Receipt", FileSource.of("receipt.pdf", bytes)))));
```

A batch's `data` takes files the same way: `client.batches().upsert(Map.of("externalId", "b-1", "data", Map.of("Receipt", FileSource.of("receipt.pdf", bytes))))` pushes
the batch, uploads each file to its field's address and writes the links (one file per field).

## Errors

A non-2xx answer throws `ObensApiException` (`status()`, `body()`); `401` = missing, wrong, revoked or expired key.
Network failures throw `ObensException`.

Full endpoint reference: `traceability-core/api-docs/integration/readme.md`.

## License

MIT, see [LICENSE](LICENSE).
