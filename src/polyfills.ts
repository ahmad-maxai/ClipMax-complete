// Runtime polyfills for older Android System WebView engines (Chrome 66+).
if (typeof Object.hasOwn !== 'function') {
  Object.defineProperty(Object, 'hasOwn', {
    value(target: object, property: PropertyKey): boolean {
      if (target === null || target === undefined) {
        throw new TypeError('Cannot convert undefined or null to object');
      }
      return Object.prototype.hasOwnProperty.call(Object(target), property);
    },
    configurable: true,
    writable: true,
  });
}

if (typeof Object.fromEntries !== 'function') {
  Object.defineProperty(Object, 'fromEntries', {
    value<T = unknown>(entries: Iterable<readonly [PropertyKey, T]>): Record<string, T> {
      const result: Record<string, T> = {};
      for (const pair of entries) {
        if (pair && (typeof pair === 'object' || typeof pair === 'function')) {
          result[String(pair[0])] = pair[1];
        }
      }
      return result;
    },
    configurable: true,
    writable: true,
  });
}

if (typeof String.prototype.replaceAll !== 'function') {
  Object.defineProperty(String.prototype, 'replaceAll', {
    value(this: string, search: string | RegExp, replacement: string | ((substring: string, ...args: unknown[]) => string)): string {
      if (search instanceof RegExp) {
        if (!search.global) {
          throw new TypeError('String.prototype.replaceAll called with a non-global RegExp argument');
        }
        return this.replace(search, replacement as string);
      }
      const key = String(search);
      if (typeof replacement === 'function') {
        const parts = this.split(key);
        let out = '';
        for (let i = 0; i < parts.length; i++) {
          if (i > 0) {
            out += replacement(key);
          }
          out += parts[i];
        }
        return out;
      }
      return this.split(key).join(String(replacement));
    },
    configurable: true,
    writable: true,
  });
}

if (typeof Array.prototype.at !== 'function') {
  Object.defineProperty(Array.prototype, 'at', {
    value<T>(this: T[], index: number): T | undefined {
      const len = this.length;
      const k = index >= 0 ? index : len + index;
      return k >= 0 && k < len ? this[k] : undefined;
    },
    configurable: true,
    writable: true,
  });
}

if (typeof String.prototype.at !== 'function') {
  Object.defineProperty(String.prototype, 'at', {
    value(this: string, index: number): string | undefined {
      const len = this.length;
      const k = index >= 0 ? index : len + index;
      return k >= 0 && k < len ? this.charAt(k) : undefined;
    },
    configurable: true,
    writable: true,
  });
}
