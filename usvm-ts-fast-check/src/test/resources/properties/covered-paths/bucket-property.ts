import { bucket } from "./buckets";

export function bucketIsPositive(value: number, priority: boolean): boolean {
    return bucket(value, priority) > 0;
}
