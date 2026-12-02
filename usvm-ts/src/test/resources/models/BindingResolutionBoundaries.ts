// @ts-nocheck
import { marker as unavailableMarker } from "./UnavailableDependency";

export class BindingResolutionBoundaries {
    static readUnavailableImport(): number {
        return unavailableMarker;
    }

    static readUnavailableHostValue(): number {
        return unavailableHostNumber;
    }
}
