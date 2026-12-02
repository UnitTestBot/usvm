function makeObject() {
    return {
        value: 3,
        read() {
            return this.value;
        },
    };
}

function callSloppyMember() {
    const object = makeObject();
    return object.read();
}

function callSloppyDetached() {
    const read = makeObject().read;
    return read();
}

function makeObjectWithSuper() {
    return {
        render() {
            return super.toString();
        },
    };
}

function createMethodWithSuper() {
    const object = makeObjectWithSuper();
    return typeof object.render === "function";
}

function callMethodWithSuper() {
    const object = makeObjectWithSuper();
    return object.render();
}
