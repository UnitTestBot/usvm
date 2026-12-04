import { BBox } from "./util/BBox.js";
import { BIGDIMEN } from "./util/lengths.js";

export function property(width: number, height: number, depth: number): boolean {
    const box = new BBox({ w: width, h: height, d: depth });
    box.clean();

    const expectedWidth = width === -BIGDIMEN ? 0 : width;
    const expectedHeight = height === -BIGDIMEN ? 0 : height;
    const expectedDepth = depth === -BIGDIMEN ? 0 : depth;
    return box.w === expectedWidth && box.h === expectedHeight && box.d === expectedDepth;
}

export function checkResult(result: boolean): boolean {
    return result;
}
