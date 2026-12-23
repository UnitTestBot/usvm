class ConstructorOwnFields {
    constructor(positive: boolean) {
        this.slot = null;
        this.values = [];
        if (positive) {
            this.optional = 5;
        }
    }

    update(input: number): void {
        this.slot = input;
        this.values[0] = this.slot;
    }

    readInitial(): boolean {
        return this.slot === null && this.values.length === 0;
    }

    readUpdated(): number {
        return this.values[0];
    }
}

class DeclaredFieldWithSameName {
    slot: boolean = true;
}

class ConstructorOwnFieldScenarios {
    check(positive: boolean): boolean {
        const input = positive ? 7 : -4;
        const subject = new ConstructorOwnFields(positive);
        const unrelated = new DeclaredFieldWithSameName();

        const optionalValue = positive ? 5 : undefined;
        const created = ("optional" in subject) === positive && subject.optional === optionalValue;
        const initial = subject.readInitial() && ("slot" in subject);
        subject.update(input);
        const updated = subject.readUpdated() === input;
        delete subject.slot;
        const removed = !("slot" in subject) && subject.slot === undefined;

        return created && initial && updated && removed && unrelated.slot;
    }

    overwriteExisting(positive: boolean): number {
        const subject = new ConstructorOwnFields(false);
        subject.slot = positive ? 7 : -4;

        return subject.slot;
    }

    redefineSlot(): number {
        const subject = new ConstructorOwnFields(false);
        Object.defineProperty(subject, "slot", { value: 42 });

        return subject.slot;
    }

    defineDeletedSlot(): number {
        const subject = new ConstructorOwnFields(false);
        delete subject.slot;
        Object.defineProperty(subject, "slot", { value: 42 });

        return "slot" in subject ? subject.slot : 0;
    }

    freezeBeforeWrite(): number {
        const subject = new ConstructorOwnFields(false);
        Object.freeze(subject);
        subject.slot = 9;

        return subject.slot;
    }

    recreateAfterDelete(): boolean {
        const subject = new ConstructorOwnFields(false);
        delete subject.slot;
        subject.slot = 7;

        return true;
    }
}
