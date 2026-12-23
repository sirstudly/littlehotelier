# Edinburgh Visitor Levy (EVL) — Cloudbeds by booking source

How the Edinburgh Visitor Levy appears on Cloudbeds folios for different booking channels and how the amounts are calculated.

---

## Overview

Edinburgh’s visitor levy is **5% of pre-VAT accommodation**, capped at the **first five consecutive eligible nights** of a stay. Levy totals use occupied guest rooms only: Cloudbeds **Splits** and **paid bed** room types are placeholders, so leftover rates on those rooms are ignored and a placeholder-only date does not consume a levy night. Cloudbeds applies EVL differently depending on whether the tax is configured as **exclusive** (added on top of the rate) or **inclusive** (carved out of a fixed OTA total).

This project uses two Cloudbeds taxes per property:

| Label                                                        | Type | Typical sources |
|--------------------------------------------------------------|---|---|
| Edinburgh Visitor Levy 2026                                  | **Exclusive** (5%) | Direct, walk-in, Hostelworld |
| Edinburgh Visitor Levy 2026 (Inclusive) | **Inclusive** (6% of net) | Booking.com, Agoda, Agoda / Priceline |

The inclusive tax is set at **6%** rather than 5% so that VAT on the levy is included in the EVL line, consistent with how the exclusive tax works on direct and Hostelworld bookings. Council remittance from either line is obtained by dividing the folio EVL total by **1.2**.

An automated adjustment job compares the folio EVL to the expected amount and posts corrections where needed (see [Automation](#automation)).

### Why exclusive for some channels and inclusive for others?

This is a **Cloudbeds folio constraint**, not a council or remittance rule. Edinburgh liability and quarterly reporting via [visitorlevy.scot](https://visitorlevy.scot/visitorlevy/) sit with the property regardless of channel.

| Model | When it fits | Guest total |
|---|---|---|
| **Exclusive** (direct, walk-in, Hostelworld) | You control pricing; levy is added on top of accommodation | Base + EVL |
| **Inclusive** (Booking.com, Agoda, Priceline) | OTA sends a **fixed total** into Cloudbeds | Fixed — EVL is carved out, not added on top |

Using the **exclusive** tax on an OTA booking would increase the folio above the channel quote (especially on prepaid / channel-collect stays). Inclusive tax splits the fixed OTA gross into net accommodation, EVL, and room VAT without changing what the guest pays.

You could simplify config by baking levy into OTA rates and showing no separate EVL line, but that hides folio visibility and makes council remittance (EVL folio total ÷ 1.2) harder. The two-tax setup keeps OTA totals aligned **and** a clear EVL line for reporting.

---

## Direct bookings

![Direct booking — reservation summary](evl/direct-booking.png)

![Direct booking — folio breakdown](evl/direct-booking-with-daily-rates.png)

The exclusive **Edinburgh Visitor Levy 2026** tax applies **5% to the final accommodation total the guest pays** (VAT-inclusive room revenue).

**Example:** 3 nights for 2 people at £168 per person-night

| Line | Amount |
|---|---:|
| Room revenue (pre-VAT) | £280.00 |
| VAT (20% of £280) | £56.00 |
| Accommodation subtotal | **£336.00** |
| EVL (5% of £336) | **£16.80** |
| **Grand total** | **£352.80** |

The £16.80 EVL line **includes VAT on the levy**. To split it:

```
Council remittance  = £16.80 ÷ 1.2 = £14.00
VAT on levy         = £14.00 × 20% = £2.80  (remit to HMRC)
```

Applying 5% to the post-VAT total produces the same result as applying 5% to the pre-VAT room rate and then adding 20% VAT on the levy.

> **Note:** On direct bookings, the **Edinburgh Visitor Levy 2026** line item includes VAT. It is **not** split into the separate VAT line on the folio.

---

## Hostelworld bookings

![Hostelworld booking — folio with commission tooltip](evl/hostelworld-booking.png)

Hostelworld bookings use the same exclusive tax as direct bookings: **5% of the final price the guest pays**.

The guest-facing total is shown when clicking the **(?)** icon next to the subtotal. Cloudbeds room rates for Hostelworld are stored **after deducting the Hostelworld commission**, so the levy Cloudbeds auto-calculates is **too low** — it misses the portion of the levy that applies to the commission.

**Example:**

| Item | Amount |
|---|---:|
| Guest pays (listed price) | £201.60 |
| Hostelworld commission | £44.35 |
| Commission as % of listed price | £44.35 ÷ £201.60 ≈ 22% |
| Cloudbeds auto-calculated EVL (on net rates) | Too low |
| **Correct EVL** | 5% × £201.60 = **£10.08** |

#ronbot automatically posts a folio adjustment to correct the levy on Hostelworld bookings at the time of booking.

### Non-refundable deposits and unpaid EVL

Bookings with exclusive EVL intentionally **exclude EVL** when autocharging — the levy is collected when the guest arrives. After a successful room/deposit charge:

- Unpaid **balance due is often entirely (or mostly) the EVL**.
- Cloudbeds may still show a **smaller EVL folio line** based on net rates (commission deducted) until/unless ronbot corrects it to listed-price EVL.
- Do not assume “balance = room remainder + tiny EVL line”; compare `balanceDue` with `visitorLevyTotal` / EVL folio lines and `channelPriceListed`.
- Bookings made early/mid-June may have been charged the whole amount prior to EVL changes were made to the payment portal and this project. There may be a small amount due for Hostelworld bookings made during this period.
- The original implementation had the EVL line include the year (ie. "Edinburgh Visitor Levy 2026"). This has been replaced with a generic "Edinburgh Visitor Levy" line. There may be existing folio records where we void the legacy line and add back in the EVL line.

### Stay length changes in Cloudbeds

When staff extend or shorten a Hostelworld stay in Cloudbeds, `channel_price_listed` / `channel_balance` stay on the **original** HW amounts. #ronbot compares the current rates with the original net, using occupied guest rooms only (Splits and paid beds excluded). Parking unused nights on those placeholders with the original rate kept is treated as a shortening:

`rateDelta = Cloudbeds occupied-room rates total − channel_balance`  
Extended stay: `levy base = (listed + rateDelta) × (eligible rates / all rates)`  
Shortened stay: `levy base = listed × (eligible rates / channel_balance)`

**Extension** (extra hotel-side nights, no HW commission on them):

| Item | Amount |
|---|---:|
| Original listed price | £60.76 |
| Cloudbeds net rates (original) | £49.82 (`channel_balance`) |
| Extension night rate | £21.00 |
| rateDelta | +£21.00 |
| Levy base | £60.76 + £21.00 = **£81.76** |
| **Correct EVL** | 5% × £81.76 = **£4.09** |

**Shortening** (nights or guests removed; commission is reduced in the same proportion, so no levy is charged on the removed part):

| Item | Amount |
|---|---:|
| Original listed price | £60.76 |
| Remaining Cloudbeds net rate | £24.91 |
| rateDelta | −£24.91 |
| Levy base | £60.76 × (£24.91 ÷ £49.82) = **£30.38** |
| **Correct EVL** | 5% × £30.38 = **£1.52** |

Without the rate delta, the job would force EVL to `5% × listed` only — clawing back extension EVL, or leaving shortened stays overcharged.

---

## Booking.com (BDC) bookings

![Booking.com booking — reservation rates](evl/bdc-booking.png)

![Booking.com booking — folio breakdown](evl/bdc-booking-with-daily-rates.png)

Booking.com uses the **inclusive** tax. The OTA total is fixed and must not change. Cloudbeds calculates inclusive taxes from **rates per person per night**, rounded to two decimal places.

**Example:** £188.80 total, 2 guests, 2 nights — £47.20 per person per night

### Why 6% inclusive (not 5%)

At a plain **5% inclusive** rate, Cloudbeds ignores “tax on the tax” — the EVL line does not include VAT on the levy:

```
Room rate ex-VAT, ex-EVL  = £47.20 ÷ 1.25 = £37.76
EVL per person per night  = £37.76 × 5%   = £1.89
EVL for 2 nights × 2 guests = £1.89 × 4  = £7.56
```

The statutory split of the same fixed guest total is:

```
Net accommodation (ex-VAT, ex-EVL)  = £188.80 ÷ 1.26 = £149.84
Council EVL                           = £149.84 × 5%    = £7.49
VAT on room + levy                    = (£149.84 + £7.49) × 20% = £31.47
Total                                 = £149.84 + £7.49 + £31.47 = £188.80
```

Cloudbeds’ 5% inclusive figure (£7.56) does not match the council amount (£7.49) and still omits VAT on the levy.

The inclusive tax is configured at **6% of net** so the EVL line includes VAT on the levy, matching the direct and Hostelworld pattern. Council remittance is always **EVL folio total ÷ 1.2**.

For the same £188.80 booking, 6% inclusive yields an EVL line of **£9.00** and council remittance of **£7.50** (vs statutory £7.49 — within rounding).

### Booking.com partner guidance

[Booking.com’s Edinburgh Visitor Levy page](https://partner.booking.com/en-gb/help/commission-invoices-tax/local-taxes/edinburgh-visitor-levy) (updated ~2026) states that:

- From **1 October 2025**, Booking.com **attributes 5%** of the nightly accommodation rate to the levy for stays from **24 July 2026**.
- The price shown on Booking.com and charged to the guest **should include** the levy (hotel collect or channel collect).
- Booking.com **cannot cap at five consecutive nights**; it attributes 5% for the whole stay. Refund any excess to the guest at departure if applicable.

---

## Agoda / Priceline bookings

Agoda / Priceline use the same **inclusive** tax and calculation as Booking.com. The OTA total is fixed in Cloudbeds and EVL is carved out of the rate — for both **hotel collect** and **channel collect** source variants (`Agoda (…)`, `Agoda / Priceline (…)`).

---

## Automation

For all booking sources above, the processor:

1. **Corrects Hostelworld levies** when Cloudbeds under-calculates due to commission, and adjusts for hotel-side extensions or shortenings vs `channel_balance` (see [Hostelworld bookings](#hostelworld-bookings)).
2. **Reduces EVL** when a stay exceeds **five eligible nights** (Cloudbeds does not reliably enforce the night cap). Placeholder Splits / paid-bed nights are not eligible nights.
3. **Logs Booking.com and Agoda / Priceline discrepancies** without writing folio changes, because the channel total is fixed and coordinated EVL/VAT/room-rate adjustments would be required.
4. On **OTA stays over five nights**, may log that Cloudbeds / the channel over-attributed levy — manual guest refund may still be needed (Booking.com documents this; Agoda has no equivalent EVL-specific guidance).

Adjustment notes on the folio are suffixed with `-RONBOT` for traceability.

---

## Quick reference

| Source | Cloudbeds tax | Levy base | EVL line includes VAT? | Council remittance |
|---|---|---|---|---|
| Direct / walk-in | Exclusive 5% | Guest accommodation total (incl. room VAT) | Yes | EVL ÷ 1.2 |
| Hostelworld | Exclusive 5% | Listed guest price ± Cloudbeds rate delta vs `channel_balance` | Yes | EVL ÷ 1.2 |
| Booking.com | Inclusive 6% of net | Per-person nightly rate (fixed OTA total) | Yes | EVL ÷ 1.2 |
| Agoda / Priceline | Inclusive 6% of net | Per-person nightly rate (fixed OTA total) | Yes | EVL ÷ 1.2 |

Numeric Cloudbeds tax IDs vary by property; labels above are the usual English names.

### External references

| Source | EVL guidance |
|---|---|
| [Edinburgh Council — businesses](https://www.edinburgh.gov.uk/business/information-businesses) | Statutory rules, remittance via visitorlevy.scot |
| [VisitScotland provider FAQs (PDF)](https://support.visitscotland.org/binaries/content/assets/bsh/2025/10/visitor-levy-faqs.pdf) | Generic OTA / provider liability |
| [Booking.com — Edinburgh Visitor Levy](https://partner.booking.com/en-gb/help/commission-invoices-tax/local-taxes/edinburgh-visitor-levy) | Include levy in rates; 5% attribution; 5-night cap refund |
| Agoda / Priceline | No Edinburgh-specific partner article found; treat as fixed-total OTA (inclusive tax in Cloudbeds) |

---

*Originally written 18 June 2026. Converted from internal project email for GitHub documentation.*
