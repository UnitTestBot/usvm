import { BBox } from './util/BBox';

export function rescale(width: number, height: number, depth: number): boolean {
    const box = new BBox({ w: width, h: height, d: depth });
    box.rescale(2);
    return box.w === 2 * width && box.h === 2 * height && box.d === 2 * depth;
}

export function append(width: number, height: number, depth: number): boolean {
    const box = new BBox({ w: width, h: height, d: depth });
    const child = new BBox({ w: 1, h: 2, d: 3 });
    box.append(child);
    return box.w === width + 1 && box.h === (height > 2 ? height : 2) && box.d === (depth > 3 ? depth : 3);
}

export function combine(width: number, height: number, depth: number): boolean {
    const box = new BBox({ w: width, h: height, d: depth });
    const child = new BBox({ w: 1, h: 2, d: 3 });
    box.combine(child, 1, 1);
    return box.w === (width > 2 ? width : 2) && box.h === (height > 3 ? height : 3)
        && box.d === (depth > 2 ? depth : 2);
}

export function updateFrom(width: number, height: number, depth: number): boolean {
    const box = new BBox({ w: width, h: height, d: depth });
    const child = new BBox({ w: 1, h: 2, d: 3 });
    child.pwidth = width > 0 ? '100%' : '';
    box.pwidth = '50%';
    box.updateFrom(child);
    return box.w === 1 && box.h === 2 && box.d === 3 && box.pwidth === (width > 0 ? '100%' : '50%');
}
