function identity(value: unknown): unknown {
    return value;
}

export class ObjectLiteralWitness {
    static exactSubnormal(): unknown {
        const actual = identity(1.1125369292536007e-308);
        return { error: { actual } };
    }
}
