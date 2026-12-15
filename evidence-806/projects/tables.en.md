# Numerical supplement for TypeScript coverage experiments

| Panel | Mode | Projects | Trials |  Outcomes | Micro % | Macro % |   Union |    Hits |
| ----- | ---- | -------: | -----: | --------: | ------: | ------: | ------: | ------: |
| main  | P100 |       85 |    255 |  899/1062 |   84.65 |   88.58 | 308/354 | 221/252 |
| main  | P160 |       85 |    255 |  907/1062 |   85.40 |   89.09 | 310/354 | 222/252 |
| main  | P    |       85 |    255 | 1002/1062 |   94.35 |   96.24 | 334/354 | 252/252 |
| main  | U    |       85 |    255 |  956/1062 |   90.02 |   91.05 | 320/354 | 239/252 |
| main  | S    |       85 |    255 |  994/1062 |   93.60 |   95.85 | 332/354 | 252/252 |
| main  | G    |       85 |    255 |  994/1062 |   93.60 |   95.85 | 332/354 | 252/252 |
| extra | P100 |       12 |     36 |   130/156 |   83.33 |   85.76 |   45/52 |   27/36 |
| extra | P160 |       12 |     36 |   133/156 |   85.26 |   86.92 |   46/52 |   30/36 |
| extra | P    |       12 |     36 |   141/156 |   90.38 |   94.10 |   47/52 |   36/36 |
| extra | U    |       12 |     36 |   123/156 |   78.85 |   83.68 |   41/52 |   33/36 |
| extra | S    |       12 |     36 |   139/156 |   89.10 |   93.40 |   47/52 |   36/36 |
| extra | G    |       12 |     36 |   141/156 |   90.38 |   94.10 |   47/52 |   36/36 |

Each project contributes one target function or method and three paired seeds. The two outcomes of each syntactic if in that function define the denominator. Micro coverage weights each outcome equally. Macro coverage gives each project equal weight. Union counts each outcome once per project across seeds. Hits count executions reaching the designated statement once per trial and exclude the unconditional clamp target.

P100 and P160 use the first 100 and 160 inputs from P, a direct Node.js fast-check run. U uses USVM alone. S runs a 160-input prefix followed by USVM. G additionally enables coverage feedback, replay prioritization and duplicate suppression. Each full run has an internal 18-second budget. We retained timely validated observations from incomplete runs and assigned zero confirmed outcomes where no such evidence exists. Paired seeds are repeated observations on the same code. Concurrent execution prevents a latency comparison.

We attempted ten complete modules and 95 extracted function bodies in the main panel, plus 22 additional bodies selected with broader scalar types and an expanded string table. We removed the entire project and seed comparison when any USVM mode returned UNSUPPORTED. We retained SOLVER_UNKNOWN and reported its paired 1,000 ms sensitivity check separately in solver-1000.csv. The original per-query limit was 250 ms. Three retained modules check functional properties. These samples do not estimate whole-project coverage or rates of property violations.

The projects.csv file contains project-level counts. The pairs.csv file identifies each seed, execution status and paired difference. The differences.csv file lists outcome identities in observer coordinates and the direct generator's first discovery index. The metrics.json file contains subset analyses, and coverage.json contains the sets behind the interactive figure. The exported tables omit the upstream source code.

We repeated all three symbolic modes for the retained project and seed pairs with at least one SOLVER_UNKNOWN. The full 18-second budget was unchanged. The separate restart experiment used 100,000 freshly generated fast-check inputs with the same seed after eligible incomplete searches. We selected this rule after reviewing the initial results and kept it outside the main comparison. The phases did not run end to end.
