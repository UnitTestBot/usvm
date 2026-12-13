export function absNegativeZero(): number {
    return Math.abs(-0);
}

export function absNaN(): number {
    return Math.abs(0 / 0);
}

export function absNegativeInfinity(): number {
    return Math.abs(-1 / 0);
}

export function minSignedZero(): number {
    return Math.min(0, -0);
}

export function minNaN(): number {
    return Math.min(1, 0 / 0, 2);
}

export function minNoArguments(): number {
    return Math.min();
}

export function maxSignedZero(): number {
    return Math.max(-0, 0);
}

export function maxInfinity(): number {
    return Math.max(-1 / 0, 1 / 0, 42);
}

export function maxNoArguments(): number {
    return Math.max();
}

export function roundNegativeHalf(): number {
    return Math.round(-0.5);
}

export function roundPositiveHalf(): number {
    return Math.round(0.5);
}

export function roundNegativeOneHalf(): number {
    return Math.round(-1.5);
}

export function roundNaN(): number {
    return Math.round(0 / 0);
}

export function ceilNegativeFraction(): number {
    return Math.ceil(-0.25);
}

export function ceilInfinity(): number {
    return Math.ceil(1 / 0);
}

export function absNoArguments(): number {
    // @ts-expect-error Arity test deliberately omits the first argument.
    return Math.abs();
}

export function absExtraArgument(): number {
    // @ts-expect-error Arity test deliberately supplies an extra argument.
    return Math.abs(-2, true);
}

export function integerPositiveZero(): boolean {
    return Number.isInteger(0);
}

export function integerNegativeZero(): boolean {
    return Number.isInteger(-0);
}

export function integerFraction(): boolean {
    return Number.isInteger(1.5);
}

export function integerNaN(): boolean {
    return Number.isInteger(0 / 0);
}

export function integerInfinity(): boolean {
    return Number.isInteger(1 / 0);
}

export function integerLargeBinary64(): boolean {
    return Number.isInteger(9007199254740992);
}

export function integerBoolean(): boolean {
    return Number.isInteger(true);
}

export function integerNoArguments(): boolean {
    // @ts-expect-error Arity test deliberately omits the first argument.
    return Number.isInteger();
}

export function integerExtraArgument(): boolean {
    // @ts-expect-error Arity test deliberately supplies an extra argument.
    return Number.isInteger(2, true);
}

export function symbolicAbs(value: number): number {
    return Math.abs(value) < 0 ? 0 : 1;
}

export function symbolicInteger(value: number): number {
    return Number.isInteger(value) ? 1 : 0;
}

export function unsupportedAbsDomain(): number {
    // @ts-expect-error Domain fallback deliberately supplies a non-number.
    return Math.abs(true);
}

export function floorNegativeFraction(): number {
    return Math.floor(-1.25);
}

export function floorNegativeZero(): number {
    return Math.floor(-0);
}

export function floorInfinity(): number {
    return Math.floor(1 / 0);
}

export function truncNegativeFraction(): number {
    return Math.trunc(-1.75);
}

export function truncNegativeSmall(): number {
    return Math.trunc(-0.25);
}

export function truncNaN(): number {
    return Math.trunc(0 / 0);
}

export function sqrtFour(): number {
    return Math.sqrt(4);
}

export function sqrtNegative(): number {
    return Math.sqrt(-1);
}

export function sqrtNegativeZero(): number {
    return Math.sqrt(-0);
}

export function sqrtInfinity(): number {
    return Math.sqrt(1 / 0);
}

export function finiteNumber(): boolean {
    return Number.isFinite(42);
}

export function finiteNaN(): boolean {
    return Number.isFinite(0 / 0);
}

export function finiteInfinity(): boolean {
    return Number.isFinite(1 / 0);
}

export function finiteBoolean(): boolean {
    return Number.isFinite(true);
}

export function nanNaN(): boolean {
    return Number.isNaN(0 / 0);
}

export function nanNumber(): boolean {
    return Number.isNaN(42);
}

export function nanBoolean(): boolean {
    return Number.isNaN(true);
}

export function safeIntegerMaximum(): boolean {
    return Number.isSafeInteger(9007199254740991);
}

export function safeIntegerAboveMaximum(): boolean {
    return Number.isSafeInteger(9007199254740992);
}

export function safeIntegerFraction(): boolean {
    return Number.isSafeInteger(1.5);
}

export function safeIntegerInfinity(): boolean {
    return Number.isSafeInteger(1 / 0);
}

export function safeIntegerBoolean(): boolean {
    return Number.isSafeInteger(true);
}

export function signPositiveZero(): number {
    return Math.sign(0);
}

export function signNegativeZero(): number {
    return Math.sign(-0);
}

export function signNaN(): number {
    return Math.sign(0 / 0);
}

export function signNegativeInfinity(): number {
    return Math.sign(-1 / 0);
}

export function signPositiveInfinity(): number {
    return Math.sign(1 / 0);
}

export function signNegativeTiny(): number {
    return Math.sign(-5e-324);
}

export function signPositiveTiny(): number {
    return Math.sign(5e-324);
}

export function signAlias(): number {
    const numeric = Math;
    return numeric.sign(-0.5);
}

export function signBoolean(): number {
    const value: any = true;
    return Math.sign(value);
}

export function signNull(): number {
    const value: any = null;
    return Math.sign(value);
}

export function signUndefined(): number {
    const value: any = undefined;
    return Math.sign(value);
}

export function signMissing(): number {
    // @ts-expect-error Deliberately exercise the missing argument.
    return Math.sign();
}

export function signExtra(): number {
    let count = 0;
    // @ts-expect-error The second argument has an effect but is not converted.
    const result = Math.sign(-2, ++count);
    return result * count;
}

export function signRecord(): number {
    const value: any = { valueOf: () => 44 };
    return Math.sign(value);
}

export function signReplaced(): number {
    const target: any = Math;
    target.sign = () => 17;
    return Math.sign(-9);
}

export function signDeleted(): number {
    const target: any = Math;
    delete target.sign;
    return Math.sign(-9);
}

class SignOwner {
    sign(a: number): number {
        return a + 22;
    }
}

export function signLocalShadow(): number {
    const Math = new SignOwner();
    return Math.sign(-3);
}

function signFromParameter(Math: SignOwner): number {
    return Math.sign(-5);
}

export function signParameterShadow(): number {
    return signFromParameter(new SignOwner());
}

export function signSymbolic(a: number): number {
    const value = Math.sign(a);
    if (value !== value) return 9;
    if (value < 0) return -1;
    if (value > 0) return 1;
    if (1 / value < 0) return -2;
    return 2;
}

export function signTerrain(a: number, b: number): number {
    if (a === 0 || b === 0 || Math.sign(a) !== Math.sign(b)) {
        const change = Math.sign(a) - Math.sign(b);
        if (change === 2) return 2;
        if (change === -2) return -2;
        return 0;
    }
    return 8;
}

export function powRecoveryFactor(): number {
    return Math.pow(2, 16);
}

export function powAlias(): number {
    const native = Math;
    return native.pow(2, -4);
}

export function powNegativeZero(): number {
    return Math.pow(2, -0);
}

export function powSmallest(): number {
    return Math.pow(2, -1074);
}

export function powLargest(): number {
    return Math.pow(2, 1023);
}

export function powBoolean(): number {
    const exponent: any = true;
    return Math.pow(2, exponent);
}

export function powNull(): number {
    const exponent: any = null;
    return Math.pow(2, exponent);
}

export function powExtra(): number {
    let counter = 0;
    // @ts-expect-error All arguments execute, even when the third is ignored.
    const value = Math.pow(2, 6, ++counter);
    return value + counter;
}

export function powOtherBase(): number {
    return Math.pow(3, 4);
}

export function powFractional(): number {
    return Math.pow(2, 1.5);
}

export function powOverflow(): number {
    return Math.pow(2, 1024);
}

export function powUnderflow(): number {
    return Math.pow(2, -1075);
}

export function powNaN(): number {
    return Math.pow(2, 0 / 0);
}

export function powMissing(): number {
    // @ts-expect-error Deliberately omit the exponent.
    return Math.pow(2);
}

export function powSymbolic(exponent: number): number {
    return Math.pow(2, exponent);
}

export function powReplaced(): number {
    const target: any = Math;
    target.pow = () => 19;
    return Math.pow(2, 16);
}

export function powDeleted(): number {
    const target: any = Math;
    delete target.pow;
    return Math.pow(2, 16);
}

class PowerOwner {
    pow(base: number, exponent: number): number {
        return base + exponent;
    }
}

export function powLocalShadow(): number {
    const Math = new PowerOwner();
    return Math.pow(2, 16);
}

function callProjectPower(Math: PowerOwner): number {
    return Math.pow(2, 7);
}

export function powParameterShadow(): number {
    return callProjectPower(new PowerOwner());
}
