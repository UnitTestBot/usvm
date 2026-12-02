class SharedCaptureBindings {
    siblingsAndEnclosing(): number {
        let value = 1;
        const read = () => value;
        const makeUpdate = () => () => { value += 2; };
        const update = makeUpdate();

        value = 4;
        const before = read();
        update();

        return 100 * before + 10 * read() + value;
    }

    separateInvocations(): number {
        const first = this.makeCounter(1);
        const second = this.makeCounter(10);

        return 100 * first() + 10 * second() + first();
    }

    private makeCounter(seed: number): () => number {
        let value = seed;
        return () => ++value;
    }

    reenterBlock(): number {
        const readers: (() => number)[] = [];
        for (let i = 0; i < 2; ++i) {
            let value = i;
            const read = () => value;
            const update = () => { value += 10; };

            readers.push(read);
            update();
        }

        const first = readers[0];
        const second = readers[1];
        return 100 * first() + second();
    }
}
