import { describe, expect, it } from 'vitest';
import { quickFix } from '../keyboardLayout';

describe('quickFix', () => {
  it('converts english layout with punctuation to russian', () => {
    expect(quickFix('ghdtn? rfr ltkf? ht,znf&')).toBe('привет, как дела, ребята?');
  });

  it('keeps normal russian text intact and fixes spaces', () => {
    expect(quickFix('привет   как дела')).toBe('привет как дела');
  });

  it('fixes common typos', () => {
    expect(quickFix('превет, как дела')).toBe('привет, как дела');
    expect(quickFix('спосибо болшое')).toBe('спасибо большое');
  });

  it('adds spaces after punctuation and keeps english words', () => {
    expect(quickFix('привет,как дела?')).toBe('привет, как дела?');
    expect(quickFix('hello world')).toBe('hello world');
  });
});
