package app.gtdial.lab;

import java.util.Arrays;

/** Zero retains the original hand color or hides the optional markings. */
final class DialAnalogStyle {
    enum Part { HOUR, MINUTE, SECOND, NUMERALS, TICKS }

    static final DialAnalogStyle DEFAULT=new DialAnalogStyle(new int[Part.values().length]);
    private final int[] colors;

    DialAnalogStyle(int[] colors){
        if(colors.length!=Part.values().length)throw new IllegalArgumentException("Цвета аналогового циферблата");
        this.colors=colors.clone();
        for(int color:this.colors)if(color!=0&&(color>>>24)!=255)
            throw new IllegalArgumentException("Цвет аналогового циферблата должен быть непрозрачным");
    }
    int color(Part part){return colors[part.ordinal()];}
    boolean isDefault(){return equals(DEFAULT);}
    DialAnalogStyle withColor(Part part,int color){
        int[] values=colors.clone();values[part.ordinal()]=color;return new DialAnalogStyle(values);
    }
    @Override public boolean equals(Object other){return other instanceof DialAnalogStyle style&&Arrays.equals(colors,style.colors);}
    @Override public int hashCode(){return Arrays.hashCode(colors);}
}
