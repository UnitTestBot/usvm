import { Mailbox } from './Subject';

export function scenario(values: number[]) {
    const result:number[]=[];const subject=new Mailbox<number>(value=>result.push(value));for(const value of values)subject.enqueue(value);subject.start();subject.start();return {result};
}

export function check(values: number[]): boolean {
    const observation = scenario(values);
    if(observation.result.length!==values.length)return false;for(let index=0;index<values.length;index++)if(observation.result[index]!==values[index])return false;return true;
}
