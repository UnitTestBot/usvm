export class ByteEpochProbe {
    static invalidated(): number {
        const bytes = new Uint8Array(1);
        bytes[0] = 17;
        const holder = { bytes };

        Math.random();

        const fresh = new Uint8Array(1);
        if (fresh[0] !== 0) throw new Error("new byte epoch");
        return holder.bytes[0];
    }
}
