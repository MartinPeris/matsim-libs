# observed-skims

Measure what public transport travellers actually experienced in the mobsim, and let the router price
it.

SwissRailRaptor routes on the timetable. A service that runs late, or arrives too full to board,
costs the traveller time the schedule never mentions — and because nothing carries that back into
routing, the next iteration sends the next traveller the same way. This contrib closes that loop for
scheduled transit. Its sibling, `contribs/drt-extensions`, closes it for on-demand feeders, and the
two compose so that a door-to-door journey can be costed on observation end to end rather than half
on measurement and half on the timetable.

## Install

```java
Controler controler = new Controler(scenario);
controler.addOverridingModule(new ObservedSkimsModule());
controler.run();
```

**Overriding**, because the module replaces bindings `SwissRailRaptorModule` has already made. Added
as an ordinary module it fails loudly, which is the good case.

Config, all optional:

```xml
<module name="observedSkims">
  <param name="waitTimeEnabled"          value="true"/>
  <param name="stopStopTimeEnabled"      value="true"/>
  <param name="binSize"                  value="900"/>
  <param name="updateWeight"             value="0.5"/>
  <param name="waitingCostFactor"        value="1.0"/>
  <param name="unreliabilityCostFactor"  value="1.0"/>
</module>
```

With both skims disabled the module binds nothing at all and SwissRailRaptor behaves exactly as it
would without it, so installing it unconditionally and switching it off in config is safe.

## What it measures

| Skim | Quantity | Key | Charged through |
| --- | --- | --- | --- |
| `ObservedTransitWaitTime` | boarding time minus the traveller's own departure time | line, route, stop, time bin | `RaptorTransferCostCalculator` |
| `ObservedTransitStopStopTime` | vehicle departure at one stop to arrival at the next | stop pair, time bin | `RaptorInVehicleCostCalculator` |

Both are rebuilt from each iteration's events and damped against the previous estimate, because a
skim feeds the routing that produces the next iteration's traffic and an undamped one oscillates.

Both publish two different quantities, and the distinction is the one thing to understand before
using this contrib:

- **the absolute time** — what a traveller should expect. Falls back to the timetable where nothing
  has been observed, so it is always a usable number.
- **the excess** — how much of that the router does not already know about. Accumulated per
  observation against the schedule *that* observation was promised, then averaged. Zero where
  nothing has been observed, so installing the skim changes no cost until it has something to say.

The excess is what the cost decorators charge. Deriving it instead by subtracting an average
scheduled time from an average observed time assumes travellers arrive at stops uniformly at random;
they read the timetable and turn up shortly before their service. That assumption, in an earlier
version of this code, reported Berlin's passengers waiting 86 minutes *less* than scheduled.

## What it writes

Per iteration, in the iteration directory:

- `observedTransitWaitSkim.csv` — `line;route;stop;binStart;observations;observedWait;scheduledWaitUniformArrival;excess`
- `observedTransitStopStopSkim.csv` — `fromStop;toStop;binStart;observations;observedTime;excess`

Only bins with a published value are written, so the files scale with what was observed rather than
with the size of the schedule. The log also carries a one-line summary per skim per iteration: the
share of bins slower than the timetable and the worst excess alongside the mean, because a skim whose
excesses are all near zero and one whose excesses cancel look identical in the mean.

## Running an experiment

A feature that changes nothing looks exactly like a feature that was never switched on.

```bash
java -cp … org.matsim.contrib.skims.run.RunObservedSkimsScenario \
     config.xml out/treatment 20 on
java -cp … org.matsim.contrib.skims.run.RunObservedSkimsScenario \
     config.xml out/control   20 off
```

The module is installed in both arms, so control and treatment differ in configuration alone rather
than in which modules were present. At least one iteration is required: with none, nothing re-routes
and no skim can change anything, which would report a null result where no experiment took place.

## Limits, stated plainly

**This is a cost channel, not a time channel.** The router still believes the traveller catches the
service the timetable promises; it merely prices that itinerary as dearer. Someone who would really
miss the connection still makes it, and that knock-on — an hour lost to a half-hourly service — is
not modelled. It is usually far larger than the cost term, so this contrib understates the true
penalty of unreliability.

**The first boarding of a trip is not a transfer**, so it never reaches the transfer hook. Excess
waiting is priced on second and subsequent boardings only: none at all on a direct trip. In a network
where most trips are direct, this contrib will appear to do very little, and that appearance is a
property of where the hook sits rather than a finding about waiting.

**`unreliabilityCostFactor` cannot be combined with SwissRailRaptor's capacity-dependent in-vehicle
cost.** Both walk the same single-pass segment iterator, so the second would find it exhausted and
cost the whole leg at zero. The constructor refuses the combination rather than returning a plausible
wrong number. Pricing crowding and unreliability together needs one calculator that walks the
segments once and applies both.

Fixing the first two limits means the same thing: rebuilding Raptor's schedule-derived data each
iteration with observed times baked in, so that unreliability changes which connections are
*reachable* and not only what they cost. That is a much larger and slower change and is the honest
next step rather than a further tuning of this one.

## Changes this required in MATSim core

SwissRailRaptor documents several pluggable cost calculators as extension points. Two could not be
implemented from outside `ch.sbb.matsim.routing.pt.raptor` at all, and both changes are additive:

- `SwissRailRaptorCore.PathElement` is now `public`, with its fields still package-private, because
  the public `RaptorTransferCostCalculator` names it in its signature.
- `RaptorInVehicleCostCalculator.RouteSegmentIterator` gains `getFromStop()` and `getToStop()`,
  defaulted to `null` so existing implementations keep compiling, without which nothing keyed by stop
  could use that hook.

A third remains: `Transfer`'s fields are package-private, so no test outside that package can build a
populated one. That is why the decorators' wiring is covered by integration tests driving a real
controler rather than by unit tests — and it is a real hazard, because an overriding module that
fails to replace a Raptor binding leaves every unit test passing while routing silently ignores
everything this contrib measures.

## Development

```bash
scripts/quality.sh
```

Formatting, lint, bug patterns, tests and a coverage floor, in one command. See [QUALITY.md](QUALITY.md).

## Credits

The wait and inter-stop measurements descend from Sergio Ordóñez's `eventsBasedPTRouter` contrib, by
way of the modernised copies in `contribs/pseudosimulation`. What is new here is the damping, the
per-observation excess, and that the result is offered to routing rather than to a surrogate mobsim.
