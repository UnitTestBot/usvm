"""Explain the zero-discriminant case using counts and a model of fast-check's integer bias."""
from collections import Counter
import json
from math import exp, gcd, isqrt, log1p
from pathlib import Path
import sys


def histogram(low, high):
    # Write a = k*u^2, c = k*v^2 with gcd(u,v)=1, k=gcd(a,c).
    # A positive b is then exactly 2*k*u*v. Only the scale k remains to be counted.
    size = (high - low).bit_length()
    assert high - low + 1 > 2 * size
    result = Counter()
    for v in range(1, isqrt(high) + 1):
        for u in range(1, v + 1):
            if gcd(u, v) != 1:
                continue
            scale = (u*u, 2*u*v, v*v)
            start = (low-1) // (u*u) + 1
            end = high // max(scale) + 1
            if end <= start:
                continue
            # Partition k where one coordinate moves between boundary and central ranges.
            points = {start, end}
            for multiplier in scale:
                for threshold in (low + size, high - size + 1):
                    first = (threshold-1) // multiplier + 1
                    if start < first < end:
                        points.add(first)
            cuts = sorted(points)
            for k, until in zip(cuts, cuts[1:]):
                lower = sum(k*m < low+size for m in scale)
                upper = sum(k*m > high-size for m in scale)
                result[lower, upper] += (until-k) * (1 if u == v else 2)
    return result


def test_small():
    for lo, hi in ((1, 63), (4, 89), (100, 1010)):
        size = (hi-lo).bit_length()
        expected = Counter()
        for a in range(lo, hi+1):
            for c in range(lo, hi+1):
                b = isqrt(4*a*c)
                if b <= hi and b*b == 4*a*c:
                    xs = (a, b, c)
                    expected[sum(x < lo+size for x in xs), sum(x > hi-size for x in xs)] += 1
        assert histogram(lo, hi) == expected


def forecast(counts, low, high, runs):
    # Idealized independent integer draws. fast-check 4.9.0 uses runIdToFrequency
    # and IntegerArbitrary.generate. Approximate trunc(log10(i)) with decimal decades.
    size = (high-low).bit_length()
    expectation = 0
    log_miss = 0
    for n in runs:
        digits = 0
        while 10**digits <= n:
            frequency = 2 + digits
            length = min(n + 1, 10**(digits + 1)) - 10**digits
            common = (1 - 1/frequency) / (high-low+1)
            p_low = common + 2 / (3*frequency*size)
            p_high = common + 1 / (3*frequency*size)
            hit = sum(amount * p_low**a * p_high**b * common**(3-a-b) for (a,b), amount in counts.items())
            expectation += length * hit
            log_miss += length * log1p(-hit)
            digits += 1
    return dict(expectedHits=expectation, probabilityNoHit=exp(log_miss))


def main():
    root = Path(sys.argv[1])
    cases = [r for r in json.loads((root / "direct_ten/runs.json").read_bytes()) if r["term"] == "automovie-roots"]
    assert len(cases) == 3 and all(r["checked"] for r in cases)
    runs = [r["counts"]["pbt"] for r in cases]
    low, high = 100, 1_000_000
    for case in cases:
        spec = json.loads((root / "direct_ten" / case["label"] / "spec.json").read_bytes())
        assert spec["domains"] == [dict(kind="integer", min=low, max=high)] * 3
    test_small()
    counts = histogram(low, high)
    total = (high-low+1)**3
    result = dict(min=low, max=high, triples=total, zero=sum(counts.values()), draws=runs,
                  uniformRate=sum(counts.values()) / total, observedHits=sum(r["hit"] for r in cases),
                  lowerAndUpperCounts={f"{a},{b}": n for (a,b), n in sorted(counts.items())},
                  model="Idealized independent draws with fast-check 4.9 integer bias and decimal decades",
                  **forecast(counts, low, high, runs))
    print(json.dumps(result, indent=2))


if __name__ == "__main__":
    main()
