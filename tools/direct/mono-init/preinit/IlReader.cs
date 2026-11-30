// Lanner Direct pre-init. GPLv3, ours; contains no game code.
using System;
using System.Collections.Generic;
using System.Reflection;
using System.Reflection.Emit;

namespace Lanner.Direct.PreInit
{
    /// <summary>Walks a method body's IL and hands out the metadata tokens it mentions. Nothing is executed.</summary>
    public static class IlReader
    {
        public enum Kind { Method, Field, Type, Token }

        public struct Ref
        {
            public Kind Kind;
            public int Token;
        }

        static readonly OpCode[] One = new OpCode[256];
        static readonly OpCode[] Two = new OpCode[256];
        static readonly bool[] HasOne = new bool[256];
        static readonly bool[] HasTwo = new bool[256];

        static IlReader()
        {
            foreach (FieldInfo f in typeof(OpCodes).GetFields(BindingFlags.Public | BindingFlags.Static))
            {
                if (f.FieldType != typeof(OpCode)) continue;
                var op = (OpCode)f.GetValue(null);
                ushort v = unchecked((ushort)op.Value);
                if (op.Size == 1) { One[v & 0xff] = op; HasOne[v & 0xff] = true; }
                else if ((v >> 8) == 0xfe) { Two[v & 0xff] = op; HasTwo[v & 0xff] = true; }
            }
        }

        /// <summary>The method, field, type and ldtoken operands of the body, in order. Stops quietly at anything it cannot decode.</summary>
        public static List<Ref> Tokens(byte[] il)
        {
            var found = new List<Ref>();
            if (il == null) return found;
            int i = 0;
            while (i < il.Length)
            {
                OpCode op;
                byte b = il[i++];
                if (b == 0xfe)
                {
                    if (i >= il.Length || !HasTwo[il[i]]) break;
                    op = Two[il[i++]];
                }
                else
                {
                    if (!HasOne[b]) break;
                    op = One[b];
                }
                int size;
                switch (op.OperandType)
                {
                    case OperandType.InlineNone: size = 0; break;
                    case OperandType.ShortInlineBrTarget:
                    case OperandType.ShortInlineI:
                    case OperandType.ShortInlineVar: size = 1; break;
                    case OperandType.InlineVar: size = 2; break;
                    case OperandType.InlineI8:
                    case OperandType.InlineR: size = 8; break;
                    case OperandType.InlineSwitch:
                        if (i + 4 > il.Length) return found;
                        size = 4 + 4 * BitConverter.ToInt32(il, i);
                        break;
                    default: size = 4; break;
                }
                if (size < 0 || i + size > il.Length) break;
                switch (op.OperandType)
                {
                    case OperandType.InlineMethod: found.Add(new Ref { Kind = Kind.Method, Token = BitConverter.ToInt32(il, i) }); break;
                    case OperandType.InlineField: found.Add(new Ref { Kind = Kind.Field, Token = BitConverter.ToInt32(il, i) }); break;
                    case OperandType.InlineType: found.Add(new Ref { Kind = Kind.Type, Token = BitConverter.ToInt32(il, i) }); break;
                    case OperandType.InlineTok: found.Add(new Ref { Kind = Kind.Token, Token = BitConverter.ToInt32(il, i) }); break;
                }
                i += size;
            }
            return found;
        }
    }
}
