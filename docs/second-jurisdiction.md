# A second jurisdiction: Peppol BIS Billing 3.0.22 to 3.1.0

I added the EU Peppol BIS Billing rules next to PINT AE to find out whether the core is tied to one
country. Two versions are registered: 3.0.22, which is in force now, and 3.1.0, which becomes
mandatory on 2027-02-22. The checker, the radar and the publisher's own unit tests all run on both.

Every number below comes from a file in `results/` or, for line counts, from `git diff --numstat`:

- `results/radar-peppol-bis3-3.0.22-to-3.1.0.json`: the radar run (600 pairs per example)
- `results/unit-tests-peppol-bis3-3.0.22.json` and `results/unit-tests-peppol-bis3-3.1.0.json`:
  the publisher's unit tests, each version run against its own tests
- `results/unit-tests-peppol-bis3-3.1.0-tests-under-3.0.22.json`: the 3.1.0 tests run against the
  3.0.22 rules, to check that the tests can tell the two versions apart
- `results/examples-peppol-bis3.jsonl`: each official example under its own version

The rule files, the BIS text and the examples may not be redistributed, so none of them is in the
repository. `scripts/fetch-rules.sh` downloads them and checks their hashes. The results hold only
rule ids, counts, verdicts and edit recipes. For these two packs, `rulepacks.json` sets
`"redistributable": false`, and the radar then leaves out the rule messages and logic it writes for
PINT AE.

## What it took

| Change | Kind | Lines added / removed |
|---|---|---|
| `rulepacks.json`: two new entries | registration data | 83 / 0 |
| `scripts/fetch-rules.sh`: UBL 2.1 schema, SchXslt2, release-notes text (seven manifest lines added or changed, plus a text step) | fetch script | 69 / 14 |
| `scripts/html-to-text.py`: BIS release notes from HTML to text | fetch script | 64 / 0 |
| `rules/Validator.java`: compile Schematron with SchXslt2 and cache the result; set the global context item | engine | 46 / 2 |
| `rules/RulePack.java`: release notes as HTML as well as PDF; the `redistributable` flag | engine | 12 / 3 |
| `radar/Radar.java`: rule counts per source file; leave out rule text when it may not be copied | engine | 17 / 3 |
| `rules/UnitTests.java` and the `unit-tests` command in `cli/Main.java` | new check | 147 / 0 and 7 / 0 |
| `SecondJurisdictionTest.java` | tests | 95 / 0 |

So the engine changed by 75 lines added and 8 removed. Only the `Validator` change was needed to run
BIS at all. Of the two things it fixed, only one is about BIS rather than about the engine:

1. **Rule files published only as Schematron.** PINT AE ships ready-made XSLT, so the engine never had
   to compile anything. The PEPPOL layer of BIS ships only as `.sch`. I now run the `.sch` through
   SchXslt2's `transpile.xsl` (MIT licence, pinned to 1.11.4 and checked by hash) using the Saxon that
   was already on the classpath. The output goes to `vendor/compiled/<name>-<hash>.xslt`. The hash
   covers both the rule file and the compiler, so a changed file is compiled again and an unchanged
   one never is. No dependency was added to `pom.xml`.
2. **Schema-level variables.** The 3.1.0 PEPPOL rules read the document from a top-level `let`. Under
   plain `transform()` with no global context item, every rule stopped with XPDY0002. I now set the
   global context item to the document, as `saxon -s:` does.

Registering the packs needed no code. Each pack lists its two layers, both for Invoice and for
CreditNote, because both use the same files:

1. the official CEN EN 16931 UBL XSLT: 1.3.17 for 3.1.0, as its release notes say, and 1.3.16 for
   3.0.22, which I matched by comparing its rules with the CEN `.sch` in the 3.0.22 source
2. the PEPPOL `.sch`

Each pack also gives its two `.sch` files as the source for the rule diff, the UBL 2.1 XSD, the
examples folder, and the release-notes section to search.

PINT AE gave the same verdicts before and after these changes, byte for byte. The test
`aePacksAreUnchanged` keeps it that way.

To check the SchXslt2 path, I compiled the CEN `.sch` with it and ran that in place of the official
CEN XSLT, on both versions. The unit-test results were the same, and so was the verdict on every
example.

## Rule counts per version

From `rule_counts` and `rule_counts_by_source`. Invoice and CreditNote run the same files, so both
have the same counts.

| Source file | 3.0.22 | 3.1.0 |
|---|---|---|
| `CEN-EN16931-UBL.sch` | 979 | 982 |
| `PEPPOL-EN16931-UBL.sch` | 165 | 294 |
| Total per document type | 1144 | 1276 |

No rule id appears in both layers: 979 + 165 = 1144 and 982 + 294 = 1276.

## Checks under each version

**Official examples** (`results/examples-peppol-bis3.jsonl`). In the `examples` folder, 10 of 10
pass under 3.0.22 and 10 of 10 pass under 3.1.0. In `national-examples`, the Norwegian example
passes under both versions. Both Greek examples fail under both versions:

- Both fail `SP-XSD`, because `cac:AdditionalDocumentReference` sits in a place the UBL 2.1 schema
  does not allow. So these two official files are not schema-valid as published.
- `GR-base-example-TaxRepresentative.xml` also fails `BR-06` (no Seller name) under both versions.
- Under 3.1.0 only, both fail `BR-CO-09`, and the tax-representative file also fails
  `PEPPOL-EN16931-R221`. The `BR-CO-09` change is explained below.

**Unit tests.** Each test in the publisher's `unit-*` folders says which rule ids must not fire
(`success`), must fire as fatal (`error`, sometimes with an exact count) or must fire as a warning.
I run the document fragment through the business rules only, because the fragments are not complete
invoices.

| | 3.0.22 | 3.1.0 |
|---|---|---|
| Test files | 241 | 251 |
| Tests run (UBL Invoice and CreditNote) | 674 | 711 |
| Skipped, no UBL rules for that root: CrossIndustryInvoice / StandardBusinessDocument / Order | 351 / 14 / 4 | 360 / 23 / 4 |
| `success` assertions as expected | 319 of 319 | 379 of 379 |
| `error` assertions as expected | 256 of 256 | 335 of 335 |
| `warning` assertions as expected | 108 of 108 | 48 of 48 |
| Tests expecting a failure where every expected rule fired | 355 of 355 | 374 of 374 |

There are no failures to explain. To check that the runner can tell versions apart, I ran the 3.1.0
tests against the 3.0.22 rules. Of the 374 tests that expect a failure, 95 do not get it. By
assertion: `success` 377 of 379, `error` 254 of 335, `warning` 33 of 48. Most of the misses are the
rules that 3.1.0 made fatal (`PEPPOL-COMMON-R054`, `R055`, `R056-1`, `R057`) and the rules it added
(`PEPPOL-COMMON-R058`, `R059`, `R062`, `SK-R-001` to `SK-R-007`, `PEPPOL-EN16931-R257`, `R258`).

## What changed from 3.0.22 to 3.1.0

The radar found 242 rule ids whose source changed. It ran 15 distinct examples: the 10 from 3.0.22
and the 5 that 3.1.0 changed. Each change is described by source and by behaviour. "Stricter" means
some well-shaped variant passes the rule under 3.0.22 and fails it under 3.1.0. "Looser" means the
reverse.

| Source change | Rules | CEN layer | PEPPOL layer | Behaviour difference found | Not listed by ID in the release notes |
|---|---|---|---|---|---|
| ADDED | 153 | 23 | 130 | 111 (all stricter) | 141 |
| REMOVED | 21 | 20 | 1 | 13 (all looser) | 20 |
| LOGIC | 42 | 13 | 29 | 4 (3 stricter, 1 looser) | 30 |
| SEVERITY | 5 | 0 | 5 | 5 (all stricter) | 0 |
| MESSAGE | 21 | 1 | 20 | 0 | 9 |

By arm, these are the variants that went from passing under 3.0.22 to failing under 3.1.0 (`arms`):

| Arm | Pass to fail | Well-shaped variants |
|---|---|---|
| blind | 1069 | 10369 |
| guided | 5339 | 29146 |
| pair | 505 | 7166 |
| guided_pair | 355 | 4390 |
| example | 5 | 15 |

No arm found a variant that went the other way, from failing to passing.

The main changes:

- **Cardinality rules, PEPPOL layer.** 120 of the added rules are `PEPPOL-EN16931-R141` to `R276`.
  The radar found a behaviour difference for 96 of them. The release notes describe them as one range
  with an exclusion list. They do not list them one by one, so a strict id match finds only `R276`.
- **IGIC and IPSI rules renamed, CEN layer.** `BR-AF-01..10` were removed and `BR-IG-01..10` added;
  `BR-AG-01..10` were removed and `BR-IP-01..10` added. For every pair, the witnesses are the same
  edit, and the variant counts are equal (for example, 95 for `BR-AF-01` and `BR-IG-01`, and 108 for
  `BR-AG-01` and `BR-IP-01`). One edit, setting a document-level allowance's tax category to `L`,
  fails `BR-AF-01` under 3.0.22 and `BR-IG-01` under 3.1.0. So the verdict does not change; only the
  rule id does. The 3.1.0 notes explain which ids mean IGIC and IPSI, but they do not list any
  `BR-AF`, `BR-AG`, `BR-IG` or `BR-IP` rule by ID.
- **Identifier formats made fatal.** `PEPPOL-COMMON-R054`, `R055`, `R056-1`, `R056-2` and `R057` went
  from warning to fatal (72, 69, 82, 31 and 79 stricter variants). All five are listed by ID in the
  release notes.
- **GLN check.** `PEPPOL-COMMON-R040` now needs exactly 13 digits. This change had the most stricter
  variants (17147). Five of the ten 3.0.22 examples fail it under 3.1.0 with no edit at all, which
  is why 3.1.0 ships corrected copies of those five.
- **Greek VAT prefix.** CEN 1.3.17 dropped `EL` from the country list in `BR-CO-09` (341 stricter
  variants). The 3.1.0 release notes say this on purpose: the Greek prefix is not accepted until a
  change request comes in.
- **New CEN cardinality rules.** `UBL-SR-57`, `UBL-SR-58` and `UBL-SR-59` were added. Only
  `UBL-SR-59` is listed by ID in the release notes.
- **Delivery party name.** `UBL-SR-25` now needs the name exactly once when a delivery party is
  present, where before it allowed at most one (65 stricter variants).
- **Invoice type code 389.** `PEPPOL-EN16931-P0100` now accepts code 389 (17 looser variants). It is
  not listed by ID in the release notes, which talk about 389 under `P0112`.
- **Greek rule removed.** `GR-R-001-5` was removed (43 looser variants) and is listed by ID.

## Release notes against the rule diff

The radar searches only the 3.1.0 section of the notes, and it counts a rule as listed only when its
exact id appears there. 42 of the 242 changed ids are listed by ID. The ones that are not:

- **ADDED (141):** `BR-IG-01..10`, `BR-IP-01..10`, `UBL-SR-57`, `UBL-SR-58`, and 119 of the
  `PEPPOL-EN16931-R141..R275` cardinality rules. The notes describe those rules only as a range.
- **REMOVED (20):** `BR-AF-01..10` and `BR-AG-01..10`.
- **LOGIC (30):**
  - `BR-CL-03`, `04`, `05`, `08`, `10`, `11`, `21`, `22`, `25`, `26` (code lists; the notes give a
    new code-list date but list no rule ids)
  - `GR-R-001-2`, `3`, `4`, `6`, `7`, `GR-R-002`, `GR-R-004-1`, `GR-R-004-2`, `GR-R-005`,
    `GR-R-006`, `GR-R-010`, `GR-S-008-1`
  - `IT-R-001..004`, `NO-R-001`, `NO-R-002`
  - `PEPPOL-EN16931-P0100`, `UBL-SR-44`
- **MESSAGE (9):** `DE-R-019`, `DE-R-020`, `DE-R-026`, `DE-R-027`, `DE-R-028`, `IS-R-001`,
  `SE-R-003`, `SE-R-012`, `UBL-CR-674`.

Of these, the ones with a behaviour difference are:

- the 96 range rules
- 12 of the 20 IGIC and IPSI added rules, and 12 of the 20 removed ones
- `UBL-SR-57`, `UBL-SR-58`
- `PEPPOL-EN16931-P0100`

The IGIC and IPSI rules give the same verdict under a new id. Apart from those, the unlisted
changes that alter a verdict are the 96 range rules, `UBL-SR-57`, `UBL-SR-58` and `P0100`.

## Witnesses

Each witness is an official example plus a list of edits, taken from `witness_stricter` or
`witness_looser`. The radar keeps the witness with the fewest edits.

| Rule | Example | Edits | Fatal under 3.0.22 | Fatal under 3.1.0 |
|---|---|---|---|---|
| `PEPPOL-COMMON-R040` | `3.0.22/base-creditnote-correction.xml` | none | none | `PEPPOL-COMMON-R040` |
| `BR-CO-09` | `3.0.22/Allowance-example.xml` | set the buyer's `cac:PartyTaxScheme/cbc:CompanyID` to `EL` | none | `BR-CO-09` |
| `PEPPOL-COMMON-R054` | `3.0.22/Allowance-example.xml` | set the buyer's `cac:PartyIdentification/cbc:ID/@schemeID` to `0106` | none | `PEPPOL-COMMON-R054` |
| `PEPPOL-COMMON-R057` | `3.0.22/Allowance-example.xml` | set the same `@schemeID` to `0217` | none | `PEPPOL-COMMON-R057` |
| `UBL-SR-58` | `3.0.22/Allowance-example.xml` | remove `cac:PaymentMeans/cac:PayeeFinancialAccount/cac:FinancialInstitutionBranch/cbc:ID` | `PEPPOL-EN16931-R008` | `PEPPOL-EN16931-R008`, `PEPPOL-EN16931-R257`, `UBL-SR-58` |
| `PEPPOL-EN16931-P0100` (looser) | `3.0.22/Allowance-example.xml` | set `cbc:InvoiceTypeCode` to `389` | `PEPPOL-EN16931-P0100`, `PEPPOL-EN16931-P0112` | `PEPPOL-EN16931-P0112` |
| `BR-AF-01` to `BR-IG-01` | `3.0.22/Allowance-example.xml` | set `cac:AllowanceCharge/cac:TaxCategory/cbc:ID` to `L` | `BR-AF-01`, `BR-S-08` | `BR-IG-01`, `BR-S-08` |

The first five rows are whole documents that pass 3.0.22 and fail 3.1.0. For the other direction,
the radar found no whole document: its looser witnesses still fail some other rule under 3.1.0. I
built one by hand from `3.1.0/base-example.xml`:

1. set `cbc:InvoiceTypeCode` to `389`
2. set the seller's `cac:PostalAddress/cac:Country/cbc:IdentificationCode` to `DE`
3. set the buyer's `cac:PostalAddress/cac:Country/cbc:IdentificationCode` to `DE`
4. add a `cac:Contact` with a name, phone and email to the seller party, which `DE-R-002` needs when
   both parties are German

This fails `PEPPOL-EN16931-P0100` under 3.0.22 and passes under 3.1.0. The test
`germanSelfBilledInvoicePassesOnlyUnderTheNewVersion` runs it, and
`greekVatPrefixFailsOnlyUnderTheNewVersion` runs the `BR-CO-09` edit on the 3.1.0 base example.

## What did not work

- **Warning-only rules are not visible to the radar.** The radar compares fatal verdicts. Ten added
  rules are warnings (`PEPPOL-COMMON-R058`, `R059`, `R062`, `SK-R-001..007`), so they always show "no
  difference found". The unit-test cross-check above does catch them.
- **Some real changes were missed.** The release notes describe changes to `DE-R-T02` (warning to
  fatal; it applies only when both parties are German), `SE-R-006` (now domestic only),
  `PEPPOL-COMMON-R043` and `PEPPOL-EN16931-P0112`. The radar shows "no difference found" for all four. The cross-check shows
  differences for the first three (for example, two `DE-R-T02` tests and two `SE-R-006` tests). To
  reach them, the radar would need several coordinated edits, such as both parties in one country
  plus a particular field. Single edits and random pairs did not get there. In total, the radar found
  no behaviour difference for 109 of the 242 changed ids: 42 added (10 of them warnings), 8 removed,
  38 logic changes and all 21 message-only changes.
- **No whole-document flip from fail to pass.** Every arm reports 0 for fail to pass. The one I give
  above I built by hand, and it needs four edits, one of which adds an element.
- **Engine errors on some variants.** A few variants with a duplicated `cbc:StartDate` stop the
  official rules with an XPath type error (XPTY0004). The engine reports this as `SP-ENGINE`, not as
  a rule verdict.
- **Two official examples are not schema-valid.** The Greek national examples fail the UBL 2.1
  schema under both versions, so I did not use them as radar examples.
- **CII is not covered.** BIS also publishes CII rules. I registered only UBL, so the 351 and 360
  CrossIndustryInvoice unit tests are skipped. The same goes for the Order and
  StandardBusinessDocument tests.

## How to reproduce

```sh
scripts/fetch-rules.sh                       # downloads, checks hashes, unpacks, makes the text files
mvn -o package
java -jar target/secondpass-0.1.0.jar validate peppol-bis3 3.1.0 <invoice.xml>
java -jar target/secondpass-0.1.0.jar unit-tests peppol-bis3 3.1.0 \
  vendor/peppol-bis3/3.1.0/src/peppol-bis-invoice-3-3.1.0/rules results/unit-tests-peppol-bis3-3.1.0.json
java -jar target/secondpass-0.1.0.jar radar peppol-bis3 3.0.22 3.1.0 \
  results/radar-peppol-bis3-3.0.22-to-3.1.0.json 600
SECONDPASS_HOME=$PWD mvn -o test
```

All of these read `rulepacks.json` and `vendor/` from `SECONDPASS_HOME`, or from the current folder
when it is not set. The tests copy this checkout's `rulepacks.json` and link to
`$SECONDPASS_HOME/vendor`. Without those files, the tests are skipped.
