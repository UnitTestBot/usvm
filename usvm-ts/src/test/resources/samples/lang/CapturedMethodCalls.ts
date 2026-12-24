// @ts-nocheck
// noinspection JSUnusedGlobalSymbols

class ShadowMath {
    floor(ignored: number): number {
        return 7;
    }
}

class CapturedMethodCalls {
    value = 3;

    read(ignored: number): number {
        return this.value;
    }

    replace(): number {
        this.read = () => 9;
        return 0;
    }

    methodSelectedBeforeArgument(): number {
        const receiver = new CapturedMethodCalls();
        receiver.value = 3;
        return receiver.read(receiver.replace());
    }

    shadowedBuiltinClassMethod(): number {
        const Math = new ShadowMath();
        return Math.floor(5);
    }

    callbackSelectedBeforeArgument(): number {
        const holder = {
            value: 4,
            read: function (ignored: number): number { return this.value; }
        };
        const replace = (): number => {
            holder.read = () => 8;
            return 0;
        };
        return holder.read(replace());
    }

    directProjection(): number {
        const receiver = new DirectProjection();
        return receiver.project(3);
    }

    inheritedProjection(): number {
        const receiver = new InheritedProjection();
        return receiver.project(3);
    }

    storedProjection(): number {
        const receiver = new StoredProjection();
        return receiver.project(3);
    }

    inheritedFieldProjection(): number {
        const receiver = new InheritedFieldProjection();
        return receiver.project(3);
    }

    replacedProjection(): number {
        const receiver = new DirectProjection();
        receiver.project = (value: number): number => value + 15;
        return receiver.project(3);
    }
}

interface Projection {
    project: (value: number, offset?: number) => number;
}

class DirectProjection implements Projection {
    base = 7;

    project(value: number, offset = 2): number {
        return this.base + value + offset;
    }
}

class InheritedProjection extends DirectProjection implements Projection {}

class StoredProjection implements Projection {
    project = (value: number): number => value + 21;
}

class ProjectionHolder {
    project = (value: number): number => value + 30;
}

class InheritedFieldProjection extends ProjectionHolder implements Projection {}
