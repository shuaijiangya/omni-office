package cn.bugstack.application.reportagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Base64;
import static cn.bugstack.application.reportagent.AgentMaterials.JSON;

/** Fixed document-cataloguing examples for exercising table and figure layout. */
final class ReviewFixture {
    static final String LABEL = "【固定模拟数据】";
    private static final String[] STATUS = {"待登记","已登记","已复核"};
    private ReviewFixture() {}

    static ObjectNode entry(JsonNode section) {
        String group=section.required("fixture").asText();
        String batch=group+"-"+section.required("id").asText();
        int[] counts=counts(group);
        var item=JSON.createObjectNode().put("paragraph",LABEL+" 文档样件批次 "+batch
                +"，待登记 "+counts[0]+" 份、已登记 "+counts[1]+" 份、已复核 "+counts[2]+" 份。仅供检查版式。");
        var rows=item.putArray("rows");
        rows.addArray().add("联测批次").add("登记状态").add("样件数（份）");
        for(int i=0;i<STATUS.length;i++) rows.addArray().add(batch).add(STATUS[i]).add(String.valueOf(counts[i]));
        return item;
    }

    static ObjectNode chart(JsonNode section, int number) throws IOException {
        return chart(section,number,"bar");
    }

    static ObjectNode chart(JsonNode section, int number,String style) throws IOException {
        String group=section.required("fixture").asText();
        int[] values=counts(group);
        String caption="图 "+number+"　"+LABEL+" "+group+" 文档样件登记分布";
        var canvas=new BufferedImage(800,250,BufferedImage.TYPE_INT_RGB);
        Graphics2D g=canvas.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING,RenderingHints.VALUE_ANTIALIAS_ON);
            g.setColor(Color.WHITE);g.fillRect(0,0,800,250);
            g.setColor(new Color(28,52,71));g.setFont(new Font(Font.SANS_SERIF,Font.BOLD,24));
            g.drawString(group+"  /  文档样件登记分布（份）",22,39);
            g.setFont(new Font(Font.SANS_SERIF,Font.PLAIN,22));
            if(style.equals("radar") || style.equals("donut")) drawProfile(g,values,style);
            else for(int i=0;i<values.length;i++) {
                if ("line".equals(style)) {
                    int x=110+i*280,y=188-values[i]*10;
                    g.setColor(new Color(32,120,112));g.setStroke(new BasicStroke(4));
                    if(i>0)g.drawLine(x-280,188-values[i-1]*10,x,y);
                    g.fillOval(x-5,y-5,10,10);g.setColor(Color.DARK_GRAY);
                    g.drawString(String.valueOf(values[i]),x-7,y-12);g.drawString(STATUS[i],x-28,226);continue;
                }
                int y=68+55*i, width=values[i]*45;
                g.setColor(new Color(28,52,71));g.drawString(STATUS[i],22,y+21);
                g.setColor(i==2?new Color(32,120,112):new Color(63,108,146));g.fillRect(114,y,width,24);
                g.setColor(Color.DARK_GRAY);g.drawString(String.valueOf(values[i]),128+width,y+21);
            }
        } finally {g.dispose();}
        var out=new ByteArrayOutputStream();ImageIO.write(canvas,"png",out);
        return JSON.createObjectNode().put("type","image").put("mime","image/png").put("chartStyle",style).put("caption",caption)
                .put("alt",caption+"，待登记 "+values[0]+"，已登记 "+values[1]+"，已复核 "+values[2])
                .put("data",Base64.getEncoder().encodeToString(out.toByteArray()));
    }

    private static void drawProfile(Graphics2D g,int[] values,String style){
        Color[] colors={new Color(57,105,157),new Color(40,134,119),new Color(195,121,57)};
        if(style.equals("donut")){
            int sum=java.util.Arrays.stream(values).sum(),subtotal=0;
            for(int i=0;i<values.length;i++){
                int from=Math.round(360f*subtotal/sum);subtotal+=values[i];int to=Math.round(360f*subtotal/sum);
                g.setColor(colors[i]);g.fillArc(100,58,170,170,90-from,from-to);
            }
            g.setColor(Color.WHITE);g.fillOval(140,98,90,90);
            g.setColor(Color.DARK_GRAY);g.drawString(String.valueOf(sum),168,150);
        }else{
            Polygon outer=new Polygon(),data=new Polygon();int max=java.util.Arrays.stream(values).max().orElse(1);
            for(int i=0;i<values.length;i++){
                double angle=2*Math.PI*i/values.length-Math.PI/2,dx=96*Math.cos(angle),dy=88*Math.sin(angle);
                int x=200+(int)dx,y=147+(int)dy;outer.addPoint(x,y);data.addPoint(200+(int)(dx*values[i]/max),147+(int)(dy*values[i]/max));
                g.setColor(Color.LIGHT_GRAY);g.drawLine(200,147,x,y);
                g.setColor(Color.DARK_GRAY);g.drawString(STATUS[i],x-25,y+(i==0?-2:24));
            }
            g.setColor(Color.LIGHT_GRAY);g.drawPolygon(outer);
            g.setColor(new Color(40,134,119,95));g.fillPolygon(data);g.setColor(colors[1]);g.drawPolygon(data);
        }
        for(int i=0;i<values.length;i++){
            int y=85+i*50;g.setColor(colors[i]);g.fillRect(390,y-15,16,16);
            g.setColor(Color.DARK_GRAY);g.drawString(STATUS[i]+"　"+values[i]+" 份",425,y);
        }
    }

    private static int[] counts(String group) {
        switch(group) {
            case "QA-A":return new int[]{2,7,11};
            case "QA-B":return new int[]{4,9,6};
            case "QA-C":return new int[]{3,5,8};
            default:throw new IllegalArgumentException("未知文档样件组");
        }
    }
}
